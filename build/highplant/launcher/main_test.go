package main

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

func TestProjectForSource(t *testing.T) {
	for _, test := range []struct{ edition, manifest, source string }{
		{"highplant-rust", "Cargo.toml", "main.rs"},
		{"highplant-cpp", "CMakeLists.txt", "main.cpp"},
		{"highplant-cpp", "CMakeLists.txt", "example.c"},
	} {
		t.Run(test.source, func(t *testing.T) {
			root := filepath.Join(t.TempDir(), "hello world")
			dir := filepath.Join(root, "src")
			if err := os.MkdirAll(dir, 0755); err != nil {
				t.Fatal(err)
			}
			source := filepath.Join(dir, test.source)
			for _, file := range []string{filepath.Join(root, test.manifest), source} {
				if err := os.WriteFile(file, nil, 0644); err != nil {
					t.Fatal(err)
				}
			}
			input := []string{source}
			if got := projectArguments(test.edition, input); !reflect.DeepEqual(got, []string{root, source}) {
				t.Fatalf("missing build root: %v", got)
			}
			if err := os.Mkdir(filepath.Join(dir, ".git"), 0755); err != nil {
				t.Fatal(err)
			}
			if got := projectArguments(test.edition, input); !reflect.DeepEqual(got, input) {
				t.Fatalf("crossed nested repository boundary: %v", got)
			}
		})
	}
}

func TestKeepOptions(t *testing.T) {
	for _, args := range [][]string{nil, {"--version"}, {"--line", "42", "hello.rs"}} {
		if got := projectArguments("highplant-rust", args); !reflect.DeepEqual(got, args) {
			t.Fatalf("unexpected arguments: %v", got)
		}
	}
}
