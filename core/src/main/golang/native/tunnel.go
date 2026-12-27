package main

//#include "bridge.h"
import "C"

import (
	"encoding/json"
	"unsafe"

	"cfa/native/app"
	"cfa/native/progress"
	"cfa/native/tunnel"
)

//export queryTunnelState
func queryTunnelState() *C.char {
	mode := tunnel.QueryMode()

	response := &struct {
		Mode string `json:"mode"`
	}{mode}

	return marshalJson(response)
}

//export queryNow
func queryNow(upload, download *C.uint64_t) {
	up, down := tunnel.Now()

	*upload = C.uint64_t(up)
	*download = C.uint64_t(down)
}

//export queryTotal
func queryTotal(upload, download *C.uint64_t) {
	up, down := tunnel.Total()

	*upload = C.uint64_t(up)
	*download = C.uint64_t(down)
}

//export queryConnections
func queryConnections() *C.char {
	return marshalJson(tunnel.QueryConnections())
}

//export queryConnection
func queryConnection(id C.c_string) *C.char {
	info := tunnel.QueryConnection(C.GoString(id))
	if info == nil {
		return nil
	}
	return marshalJson(info)
}

//export closeConnection
func closeConnection(id C.c_string) C.int {
	if tunnel.CloseConnection(C.GoString(id)) {
		return 1
	}
	return 0
}

//export closeAllConnections
func closeAllConnections() {
	tunnel.CloseAllConnections()
}

//export queryGroupNames
func queryGroupNames(excludeNotSelectable C.int) *C.char {
	return marshalJson(tunnel.QueryProxyGroupNames(excludeNotSelectable != 0))
}

//export queryGroup
func queryGroup(name C.c_string, sortMode C.c_string) *C.char {
	n := C.GoString(name)
	s := C.GoString(sortMode)

	mode := tunnel.Default

	switch s {
	case "Title":
		mode = tunnel.Title
	case "Delay":
		mode = tunnel.Delay
	}

	response := tunnel.QueryProxyGroup(n, mode, app.SubtitlePattern())

	if response == nil {
		return nil
	}

	return marshalJson(response)
}

//export querySelectorNow
func querySelectorNow(name C.c_string) *C.char {
	current, ok := tunnel.QuerySelectorNow(C.GoString(name))
	if !ok {
		return nil
	}

	return C.CString(current)
}

//export queryNotificationProxy
func queryNotificationProxy(refresh C.int) *C.char {
	return marshalJson(tunnel.QueryNotificationProxy(refresh != 0))
}

//export queryDashboard
func queryDashboard(request C.c_string) *C.char {
	var q tunnel.DashboardQuery
	if err := json.Unmarshal([]byte(C.GoString(request)), &q); err != nil {
		return marshalJson(map[string]string{"error": err.Error()})
	}
	return marshalJson(tunnel.Dashboard(q))
}

//export clearProxyFixed
func clearProxyFixed(name C.c_string) C.int {
	if tunnel.ClearProxyFixed(C.GoString(name)) {
		return 1
	}
	return 0
}

//export healthCheck
func healthCheck(completable unsafe.Pointer, name C.c_string, callback unsafe.Pointer, target C.c_string, settings C.c_string) {
	var options tunnel.TestSettings
	_ = json.Unmarshal([]byte(C.GoString(settings)), &options)
	var proxyName *string
	if target != nil {
		value := C.GoString(target)
		proxyName = &value
	}
	go func(name string) {
		defer C.release_object(completable)
		var report func([]progress.Delay) bool
		if callback != nil {
			defer C.release_object(callback)
			report = func(delays []progress.Delay) bool {
				return C.url_test_report(callback, marshalJson(delays)) != 0
			}
		}
		err := tunnel.HealthCheck(name, report, proxyName, options)
		C.complete(completable, marshalString(err))
	}(C.GoString(name))
}

//export healthCheckAll
func healthCheckAll() {
	tunnel.HealthCheckAll()
}

//export patchSelector
func patchSelector(selector, name C.c_string, disconnect C.int) C.int {
	s := C.GoString(selector)
	n := C.GoString(name)

	if tunnel.PatchSelector(s, n, disconnect != 0) {
		return 1
	}

	return 0
}

//export queryProviders
func queryProviders() *C.char {
	return marshalJson(tunnel.QueryProviders())
}

//export updateProvider
func updateProvider(completable unsafe.Pointer, pType C.c_string, name C.c_string) {
	go func(pType, name string) {
		C.complete(completable, marshalString(tunnel.UpdateProvider(pType, name)))

		C.release_object(completable)
	}(C.GoString(pType), C.GoString(name))
}

//export suspend
func suspend(suspended C.int) {
	tunnel.Suspend(suspended != 0)
}
