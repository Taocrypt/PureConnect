//go:build (linux && !android) || (darwin && cgo)

package main

import (
	"runtime"

	"fyne.io/systray"
)

func prepareTrayProcess() {}

// Linux: some StatusNotifier hosts show the title instead of a tooltip.
// macOS: a title would be drawn next to the icon in the menu bar; skip.
func setTrayTitle(title string) {
	if runtime.GOOS == "linux" {
		systray.SetTitle(title)
	}
}
