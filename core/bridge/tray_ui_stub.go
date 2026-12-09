//go:build android || (darwin && !cgo) || !(linux || windows || darwin)

package main

// No tray in this build (Android has its notification; a macOS core built
// without cgo can't create a status item). The core then runs without one,
// as before 1.0.5.
func newTrayHost() trayHost { return nil }
