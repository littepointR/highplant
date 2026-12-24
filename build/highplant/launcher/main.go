// Copyright highplant contributors. Licensed under Apache-2.0.
package main

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

type launch struct {
	BootClassPathJarNames  []string
	AdditionalJvmArguments []string
	MainClass              string
}

type product struct {
	Name           string
	EnvVarBaseName string
	Launch         []launch
}

// An isolated file opens in the welcome screen project. Open its build root first.
func projectArguments(name string, values []string) []string {
	if len(values) != 1 || strings.HasPrefix(values[0], "-") {
		return values
	}
	manifest := map[string]string{"highplant-rust": "Cargo.toml", "highplant-cpp": "CMakeLists.txt"}[name]
	if manifest == "" {
		return values
	}
	file, err := filepath.Abs(values[0])
	if err != nil {
		return values
	}
	if stat, err := os.Stat(file); err != nil || !stat.Mode().IsRegular() {
		return values
	}
	for dir := filepath.Dir(file); filepath.Dir(dir) != dir; dir = filepath.Dir(dir) {
		if info, err := os.Stat(filepath.Join(dir, manifest)); err == nil && info.Mode().IsRegular() {
			return []string{dir, file}
		}
		if _, err := os.Stat(filepath.Join(dir, ".git")); err == nil {
			break
		}
	}
	return values
}

func start() error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	exe, err = filepath.EvalSymlinks(exe)
	if err != nil {
		return err
	}
	home := filepath.Dir(filepath.Dir(exe))
	metadata := filepath.Join(home, "product-info.json")
	jre := filepath.Join(home, "jbr")
	if runtime.GOOS == "darwin" {
		metadata = filepath.Join(home, "Resources", "product-info.json")
		jre = filepath.Join(jre, "Contents", "Home")
	}
	b, err := os.ReadFile(metadata)
	if err != nil {
		return err
	}
	var p product
	if err := json.Unmarshal(b, &p); err != nil {
		return err
	}
	if len(p.Launch) != 1 || !strings.HasPrefix(p.Name, "highplant-") {
		return fmt.Errorf("invalid product definition in %s", metadata)
	}
	if s := os.Getenv(p.EnvVarBaseName + "_JDK"); s != "" {
		jre, err = filepath.Abs(s)
		if err != nil {
			return err
		}
	}
	java := filepath.Join(jre, "bin", "java")
	if runtime.GOOS == "windows" {
		java += ".exe"
	}
	row := p.Launch[0]
	// Keep the class path relative to the installation on Windows. The command line has a length limit.
	cp := make([]string, 0, len(row.BootClassPathJarNames))
	for _, name := range row.BootClassPathJarNames {
		cp = append(cp, filepath.Join("lib", name))
	}
	args := []string{"-classpath", strings.Join(cp, string(os.PathListSeparator))}
	options := filepath.Join(home, "bin", p.Name+".vmoptions")
	for _, file := range []string{options, os.Getenv(p.EnvVarBaseName + "_VM_OPTIONS")} {
		if file == "" {
			continue
		}
		data, err := os.ReadFile(file)
		if err != nil {
			return err
		}
		for _, line := range strings.Split(string(data), "\n") {
			text := strings.TrimSpace(line)
			if text != "" && !strings.HasPrefix(text, "#") {
				args = append(args, text)
			}
		}
		options = file
	}
	args = append(args, "-Djb.vmOptionsFile="+options, "-Didea.home.path="+home)
	expand := strings.NewReplacer("$IDE_HOME", home, "%IDE_HOME%", home, "$APP_PACKAGE", home)
	for _, a := range row.AdditionalJvmArguments {
		args = append(args, expand.Replace(a))
	}
	if runtime.GOOS == "darwin" {
		args = append(args, "-Xdock:name="+p.Name, "-Xdock:icon="+filepath.Join(home, "Resources", p.Name+".icns"), "-Dapple.awt.application.name="+p.Name)
	}
	args = append(args, row.MainClass)
	for _, value := range projectArguments(p.Name, os.Args[1:]) {
		if !strings.HasPrefix(value, "-") && !filepath.IsAbs(value) {
			if _, err := os.Stat(value); err == nil {
				value, err = filepath.Abs(value)
				if err != nil {
					return err
				}
			}
		}
		args = append(args, value)
	}
	if err := os.Chdir(home); err != nil {
		return err
	}
	return run(java, args)
}

func main() {
	if err := start(); err != nil {
		reportError(err)
		os.Exit(1)
	}
}
