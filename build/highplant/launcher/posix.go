//go:build !windows

package main

import (
	"fmt"
	"os"
	"syscall"
)

func run(java string, args []string) error {
	return syscall.Exec(java, append([]string{java}, args...), os.Environ())
}

func reportError(err error) {
	fmt.Fprintln(os.Stderr, err)
}
