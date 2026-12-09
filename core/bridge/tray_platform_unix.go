//go:build !windows

package main

import (
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
)

// configureTrayHelper: a root core (Linux pkexec / macOS admin prompt for
// TUN) runs the helper as the desktop user who owns the app data (the
// attach file), with that session's environment, so the icon reaches the
// user's session bus / menu bar and 显示主窗口 starts the app unprivileged.
func configureTrayHelper(cmd *exec.Cmd, plan *TrayPlan, ownerFile string) {
	cmd.Env = mergeEnv(cmd.Env, plan.Env)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if os.Geteuid() != 0 || ownerFile == "" {
		return
	}
	fi, err := os.Stat(ownerFile)
	if err != nil {
		return
	}
	st, ok := fi.Sys().(*syscall.Stat_t)
	if !ok || st.Uid == 0 {
		return
	}
	cmd.SysProcAttr.Credential = &syscall.Credential{Uid: st.Uid, Gid: st.Gid, NoSetGroups: true}
	// Never run in root's working directory / with root's HOME.
	cmd.Dir = "/"
	if _, ok := plan.Env["HOME"]; !ok {
		if u, err := user.LookupId(strconv.FormatUint(uint64(st.Uid), 10)); err == nil && u.HomeDir != "" {
			cmd.Env = mergeEnv(cmd.Env, map[string]string{"HOME": u.HomeDir, "USER": u.Username})
		}
	}
}

// launchApp starts the app (its own session, so it outlives the helper).
// macOS: `open` on the .app bundle the executable sits in.
func launchApp(exe string, env map[string]string) error {
	var cmd *exec.Cmd
	if runtime.GOOS == "darwin" {
		if i := strings.Index(exe, ".app/Contents/MacOS/"); i >= 0 {
			cmd = exec.Command("/usr/bin/open", exe[:i+len(".app")])
		} else {
			cmd = exec.Command("/usr/bin/open", "-a", exe)
		}
	} else {
		cmd = exec.Command(exe)
		cmd.Dir = filepath.Dir(exe)
	}
	cmd.Env = mergeEnv(os.Environ(), env)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if err := cmd.Start(); err != nil {
		return err
	}
	go func() { _ = cmd.Wait() }()
	return nil
}
