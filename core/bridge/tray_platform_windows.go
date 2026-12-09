//go:build windows

package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"syscall"

	"golang.org/x/sys/windows"
)

const createNoWindow = 0x08000000

// configureTrayHelper: no console window for the helper (the core is a
// console program; a detached core has no console to share).
func configureTrayHelper(cmd *exec.Cmd, _ *TrayPlan, _ string) {
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: createNoWindow}
}

// launchApp starts pureconnect.exe. From an elevated core (TUN mode) it
// goes through explorer.exe, which starts it in the user's normal,
// non-elevated context, so the UI never runs as administrator by accident.
func launchApp(exe string, _ map[string]string) error {
	var cmd *exec.Cmd
	if windows.GetCurrentProcessToken().IsElevated() {
		cmd = exec.Command(filepath.Join(os.Getenv("SystemRoot"), "explorer.exe"), exe)
	} else {
		cmd = exec.Command(exe)
		cmd.Dir = filepath.Dir(exe)
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: windows.CREATE_NEW_PROCESS_GROUP | windows.DETACHED_PROCESS}
	if err := cmd.Start(); err != nil {
		return err
	}
	go func() { _ = cmd.Wait() }()
	return nil
}
