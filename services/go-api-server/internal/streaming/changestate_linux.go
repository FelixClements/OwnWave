package streaming

import (
	"fmt"
	"io/fs"
	"syscall"
)

// changeState is what the system notes when a file changes, and no program can
// set back.
func changeState(info fs.FileInfo) string {
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return ""
	}
	return fmt.Sprintf("%d|%d", st.Ino, st.Ctim.Nano())
}
