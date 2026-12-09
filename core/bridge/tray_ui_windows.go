//go:build windows

package main

import (
	"unsafe"

	"golang.org/x/sys/windows"
)

var (
	procChangeWindowMessageFilter = windows.NewLazySystemDLL("user32.dll").NewProc("ChangeWindowMessageFilter")
	procRegisterWindowMessage     = windows.NewLazySystemDLL("user32.dll").NewProc("RegisterWindowMessageW")
)

// prepareTrayProcess: an elevated helper (TUN mode) would not receive the
// shell's tray callbacks and "TaskbarCreated" (explorer.exe runs at medium
// integrity, UIPI drops its messages to a high-integrity window). Let them
// through: WM_USER+1 is fyne.io/systray's notify-icon callback message.
func prepareTrayProcess() {
	if procChangeWindowMessageFilter.Find() != nil {
		return
	}
	const msgfltAdd = 1
	const wmUser = 0x0400
	_, _, _ = procChangeWindowMessageFilter.Call(wmUser+1, msgfltAdd)
	if name, err := windows.UTF16PtrFromString("TaskbarCreated"); err == nil {
		if id, _, _ := procRegisterWindowMessage.Call(uintptr(unsafe.Pointer(name))); id != 0 {
			_, _, _ = procChangeWindowMessageFilter.Call(id, msgfltAdd)
		}
	}
}

// The tooltip carries the title on Windows.
func setTrayTitle(string) {}
