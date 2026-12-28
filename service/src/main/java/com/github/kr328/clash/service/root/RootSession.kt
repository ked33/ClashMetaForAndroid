package com.github.kr328.clash.service.root

import android.app.Service
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.widget.Toast
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendClashStarted
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID

/** Only control messages and socket ownership queries cross the root boundary. */
internal class RootSession(private val service: Service, private val store: ServiceStore) {
    private class RouteConflict(message: String) : IllegalStateException(message)
    private val configured = CompletableDeferred<Unit>()
    private val connected = CompletableDeferred<Unit>()
    private val network = service.getSystemService<ConnectivityManager>()!!
    private val failed = service.getString(R.string.root_failed)
    private val denied = service.getString(R.string.root_denied)
    private val conflict = service.getString(R.string.root_vpn_conflict)

    suspend fun awaitReady() {
        configured.complete(Unit)
        connected.await()
    }

    suspend fun run() {
        configured.await()
        val job = currentCoroutineContext().job
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                job.cancel(CancellationException(conflict))
            }
        }
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN).build()
        network.registerNetworkCallback(request, callback)
        try {
            check(network.allNetworks.none {
                network.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }) { conflict }
            startHelper()
        } catch (e: CancellationException) {
            if (e.message == conflict) error(conflict)
            throw e
        } finally {
            network.unregisterNetworkCallback(callback)
            StatusProvider.sharingStates = "00"
        }
    }

    private suspend fun startHelper() {
        val address = "cmfa-${UUID.randomUUID()}"
        val binary = File(service.applicationInfo.nativeLibraryDir, "libcmfa_root.so")
        check(binary.canExecute() && !binary.path.contains('\'')) { failed }
        // Only the installed base APK may supply code to the optional status-bar client.
        val apk = service.applicationInfo.sourceDir.orEmpty()
        val pkg = service.packageName
        val iconArgs = if (apk.startsWith('/') && apk.endsWith(".apk") &&
            ':' !in apk && '\'' !in apk && pkg.matches(Regex("[A-Za-z0-9_.]+"))) {
            " 'CLASSPATH=$apk' '$pkg'"
        } else ""
        LocalServerSocket(address).use { listener ->
            val process = try {
                ProcessBuilder("su", "-c", "exec '${binary.path}' $address ${Process.myUid()}$iconArgs")
                    .redirectErrorStream(true).start()
            } catch (e: Exception) {
                throw IllegalStateException(denied, e)
            }
            var accepted = false
            try {
                val deadline = SystemClock.elapsedRealtime() + 30000
                suspend fun acceptRoot(): LocalSocket {
                    val poll = StructPollfd().apply {
                        fd = listener.fileDescriptor
                        events = OsConstants.POLLIN.toShort()
                    }
                    while (SystemClock.elapsedRealtime() < deadline) {
                        currentCoroutineContext().ensureActive()
                        if (Os.poll(arrayOf(poll), 200) > 0) {
                            val client = listener.accept()
                            if (client.peerCredentials.uid == 0) return client
                            client.close()
                        }
                        if (runCatching { process.exitValue() }.isSuccess) break
                    }
                    error(denied)
                }
                acceptRoot().use { control ->
                    acceptRoot().use { diag ->
                        check(control.peerCredentials.pid == diag.peerCredentials.pid) { failed }
                        accepted = true
                        attach(control, diag)
                    }
                }
            } finally {
                if (!accepted) {
                    process.destroy()
                } else {
                    // Closing the control socket requests rollback. Give the helper time to
                    // release cmfa0 before an access-control change restarts the service.
                    withContext(NonCancellable) {
                        val deadline = SystemClock.elapsedRealtime() + 2500
                        while (runCatching { process.exitValue() }.isFailure &&
                            SystemClock.elapsedRealtime() < deadline) delay(50)
                        when (runCatching { process.exitValue() }.getOrNull()) {
                            null -> Log.w("Root helper is still cleaning up")
                            2 -> {
                                val message = service.getString(R.string.root_cleanup_failed)
                                Log.w(message)
                                Handler(Looper.getMainLooper()).post {
                                    Toast.makeText(service, message, Toast.LENGTH_LONG).show()
                                }
                            }
                            else -> Unit
                        }
                    }
                }
                runCatching { process.outputStream.close() }
                runCatching { process.inputStream.close() }
            }
        }
    }

    private fun sharingMask() = (if (store.shareWifi) 1 else 0) or (if (store.shareUsb) 2 else 0)

    private fun writePolicy(output: DataOutputStream, observeDns: Boolean) {
        val link = if (observeDns && Build.VERSION.SDK_INT >= 24)
            network.activeNetwork?.let(network::getLinkProperties) else null
        val iface = link?.let {
            dnsRetryInterface(it.interfaceName, it.dnsServers,
                Build.VERSION.SDK_INT >= 28 && it.isPrivateDnsActive)
        }
        output.writeByte(sharingMask() or (if (iface != null) 4 else 0))
        if (iface != null) output.write(iface.toByteArray(Charsets.US_ASCII).copyOf(16))
        output.flush()
    }

    private suspend fun attach(socket: LocalSocket, diag: LocalSocket) = coroutineScope {
        val input = DataInputStream(socket.inputStream)
        val output = DataOutputStream(socket.outputStream.buffered())
        val ipv6 = store.allowIpv6
        val dnsHijacking = store.dnsHijacking
        val stack = store.tunStackMode
        val congestion = store.congestion.id
        val apps = store.accessControlPackages.mapNotNull {
            runCatching { service.packageManager.getApplicationInfo(it, 0).uid }.getOrNull()
        }.toSet()
        val ranges = uidRanges(Process.myUid(), store.accessControlMode, apps)
        val changes = Channel<Unit>(Channel.CONFLATED)
        // Re-read the current default link in the writer. A queued callback may
        // refer to a link which has already been replaced or lost.
        val dnsCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                changes.trySend(Unit)
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                changes.trySend(Unit)
            }
            override fun onLost(network: Network) {
                changes.trySend(Unit)
            }
        }
        var observing = false
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "root_share_wifi" || key == "root_share_usb") changes.trySend(Unit)
        }
        val interrupt = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                runCatching { socket.shutdownOutput() }
                runCatching { socket.shutdownInput() }
            }
        }
        var attached = false
        store.preferences.registerOnSharedPreferenceChangeListener(listener)
        try {
            socket.soTimeout = 15000
            output.writeInt((if (ipv6) 1 else 0) or (if (store.bypassPrivateNetwork) 2 else 0)
                or (if (dnsHijacking) 4 else 0))
            output.writeInt(ranges.size)
            for (range in ranges) {
                output.writeInt(range.first)
                output.writeInt(range.last)
            }
            output.flush()
            when (input.read()) {
                'T'.code -> Unit
                'C'.code -> throw RouteConflict(service.getString(R.string.root_route_conflict))
                else -> error(failed)
            }
            val device = checkNotNull(socket.ancillaryFileDescriptors?.singleOrNull()) { failed }
            val uidLookup = OwnerLookup(diag)
            val fd = try {
                ParcelFileDescriptor.dup(device).detachFd()
            } finally {
                Os.close(device)
            }
            Clash.startTun(
                fd, stack, congestion,
                if (ipv6) "172.19.0.1/30,fdfe:dcba:9876::1/126" else "172.19.0.1/30",
                rootDnsAddresses(ipv6, hijack = false),
                rootDnsAddresses(ipv6, hijack = dnsHijacking),
                markSocket = null,
                querySocketUid = uidLookup::query,
            )
            attached = true
            ensureActive()
            // Only publish routes once the Go listener is reading the descriptor.
            if (dnsHijacking && ranges.isNotEmpty() && Build.VERSION.SDK_INT >= 24) {
                network.registerDefaultNetworkCallback(dnsCallback)
                observing = true
            }
            writePolicy(output, observing)
            check(input.read() == 'R'.code) { failed }
            socket.soTimeout = 0
            service.sendClashStarted()
            connected.complete(Unit)
            launch {
                for (ignored in changes) {
                    writePolicy(output, observing)
                }
            }
            while (isActive) {
                val wifi = input.read()
                check(wifi in '0'.code..'5'.code) { failed }
                val usb = input.read()
                check(usb in '0'.code..'5'.code) { failed }
                publish("${wifi.toChar()}${usb.toChar()}")
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is RouteConflict) throw e
            throw IllegalStateException(failed, e)
        } finally {
            if (observing) runCatching { network.unregisterNetworkCallback(dnsCallback) }
            store.preferences.unregisterOnSharedPreferenceChangeListener(listener)
            changes.close()
            interrupt.cancel()
            // EOF asks the helper to withdraw routes before the last TUN reference is released.
            runCatching { socket.shutdownOutput() }
            if (attached) Clash.stopTun()
        }
    }

    private fun publish(states: String) {
        val previous = StatusProvider.sharingStates
        StatusProvider.sharingStates = states
        states.forEachIndexed { i, state ->
            if (state >= '3' && previous[i] != state) {
                val name = service.getString(if (i == 0) R.string.root_wifi else R.string.root_usb)
                val msg = service.getString(
                    if (state == '5') R.string.root_restore_failed else R.string.root_iface_failed, name
                )
                Log.w(msg)
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(service, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

/** One bounded request per process-rule lookup. No query is made for ordinary packet forwarding. */
private class OwnerLookup(private val socket: LocalSocket) {
    private val input = DataInputStream(socket.inputStream)
    private val output = DataOutputStream(socket.outputStream.buffered(64))
    private var available = true

    init { socket.soTimeout = 250 }

    @Synchronized
    fun query(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): Int {
        if (!available) return -1
        val src = source.address?.address ?: return -1
        val dst = target.address?.address ?: return -1
        if (src.size != dst.size) return -1
        return try {
            output.writeByte(protocol)
            output.writeByte(src.size)
            output.writeShort(source.port)
            output.writeShort(target.port)
            output.write(src)
            output.write(dst)
            output.flush()
            input.readInt()
        } catch (_: Exception) {
            available = false // an incomplete reply cannot be reused for another tuple
            -1
        }
    }
}
