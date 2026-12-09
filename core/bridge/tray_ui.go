//go:build (linux && !android) || windows || (darwin && cgo)

package main

import (
	"os"
	"strings"

	"fyne.io/systray"
)

// fyneTray draws the icon with fyne.io/systray (Apache-2.0): Win32
// Shell_NotifyIcon on Windows and StatusNotifierItem over D-Bus on Linux
// (both pure Go), an NSStatusItem on macOS (cgo).
type fyneTray struct{}

func newTrayHost() trayHost {
	prepareTrayProcess()
	return fyneTray{}
}

func (fyneTray) run(cfg *trayHelperConfig, actions trayActions, ready func()) {
	onReady := func() {
		if strings.HasSuffix(strings.ToLower(cfg.Icon), ".ico") {
			_ = systray.SetIconFromFilePath(cfg.Icon)
		} else if b, err := os.ReadFile(cfg.Icon); err == nil && len(b) > 0 && len(b) < 4<<20 {
			systray.SetIcon(b)
		}
		title := cfg.Title
		if title == "" {
			title = "PureConnect"
		}
		systray.SetTooltip(cfg.Tooltip)
		// Linux shows the title where the host has no tooltip.
		setTrayTitle(title)
		// Left click / double click: 显示主窗口; right click: the menu.
		systray.SetOnTapped(actions.show)
		show := systray.AddMenuItem(cfg.Show, "")
		systray.AddSeparator()
		disconnect := systray.AddMenuItem(cfg.Disconnect, "")
		quit := systray.AddMenuItem(cfg.Quit, "")
		go func() {
			for {
				select {
				case <-show.ClickedCh:
					actions.show()
				case <-disconnect.ClickedCh:
					actions.disconnect()
				case <-quit.ClickedCh:
					actions.quit()
				}
			}
		}()
		ready()
	}
	systray.Run(onReady, nil)
}

func (fyneTray) setTooltip(s string) { systray.SetTooltip(s) }

func (fyneTray) quit() { systray.Quit() }
