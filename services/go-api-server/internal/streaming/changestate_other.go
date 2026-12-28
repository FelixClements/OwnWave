//go:build !linux

package streaming

import "io/fs"

// changeState is only known on Linux, where the server runs.
func changeState(fs.FileInfo) string { return "" }
