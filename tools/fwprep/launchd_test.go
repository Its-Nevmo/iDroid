// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestEnsureOwnJobs(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	if err := os.MkdirAll(xpc, 0o755); err != nil {
		t.Fatal(err)
	}
	cache := filepath.Join(xpc, "launchd.plist")
	firmware := map[string]any{"Label": "com.apple.lsd", "Program": "/usr/libexec/lsd"}
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{
		"/System/Library/LaunchDaemons/com.apple.lsd.plist": firmware}}); err != nil {
		t.Fatal(err)
	}
	if err := ensureOwnJobs(root); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(cache)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	lds := doc["LaunchDaemons"].(map[string]any)
	if !reflect.DeepEqual(lds[installerJobKey], installerJob()) {
		t.Errorf("installer job = %#v", lds[installerJobKey])
	}
	if !reflect.DeepEqual(lds["/System/Library/LaunchDaemons/com.apple.lsd.plist"], firmware) {
		t.Errorf("firmware job changed: %#v", lds["/System/Library/LaunchDaemons/com.apple.lsd.plist"])
	}

	// Once there, the cache is left as it is.
	st, _ := os.Stat(cache)
	if err := os.Chtimes(cache, st.ModTime().Add(-3600e9), st.ModTime().Add(-3600e9)); err != nil {
		t.Fatal(err)
	}
	before, _ := os.Stat(cache)
	if err := ensureOwnJobs(root); err != nil {
		t.Fatal(err)
	}
	after, _ := os.Stat(cache)
	if !after.ModTime().Equal(before.ModTime()) {
		t.Error("the cache was written again")
	}
}

func TestEnsureOwnJobsNoCache(t *testing.T) {
	if err := ensureOwnJobs(t.TempDir()); err != nil {
		t.Fatal(err)
	}
}

func TestDNSJob(t *testing.T) {
	root := t.TempDir()
	cache := filepath.Join(root, "System/Library/xpc/launchd.plist")
	daemon := filepath.Join(root, "usr/libexec/idroid-dns")
	for _, file := range []string{cache, daemon} {
		if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	const service = "com.apple.dnssd.service"
	const control = "com.apple.mDNSResponder.control"
	mdns := map[string]any{"MachServices": map[string]any{service: true, control: true}}
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{mdnsJobKey: mdns}}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(daemon, nil, 0o755); err != nil {
		t.Fatal(err)
	}
	for _, installed := range []bool{true, true, false} {
		if !installed {
			if err := os.Remove(daemon); err != nil {
				t.Fatal(err)
			}
		}
		if err := ensureOwnJobs(root); err != nil {
			t.Fatal(err)
		}
		raw, err := os.ReadFile(cache)
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		jobs := doc["LaunchDaemons"].(map[string]any)
		services := jobs[mdnsJobKey].(map[string]any)["MachServices"].(map[string]any)
		job, ok := jobs[dnsJobKey].(map[string]any)
		if ok != installed || services[control] != true || (services[service] == true) == installed {
			t.Fatalf("installed=%t: DNS job %#v, mDNS services %#v", installed, job, services)
		}
		if installed && job["MachServices"].(map[string]any)[service] != true {
			t.Fatal("bridge did not claim DNS-SD")
		}
	}
}

func TestLocationJob(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	cache := filepath.Join(xpc, "launchd.plist")
	daemon := filepath.Join(root, "usr/libexec/idroid-locationd")
	launchdDB := filepath.Join(root, "private/var/db/com.apple.xpc.launchd")
	for _, dir := range []string{xpc, filepath.Dir(daemon), launchdDB} {
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	const locationdKey = "/System/Library/LaunchDaemons/com.apple.locationd.plist"
	locationd := map[string]any{
		"Label":        "com.apple.locationd",
		"RunAtLoad":    true,
		"KeepAlive":    true,
		"MachServices": map[string]any{"com.apple.locationd.registration": true},
	}
	if err := writePlist(cache+".orig", map[string]any{"LaunchDaemons": map[string]any{locationdKey: locationd}}); err != nil {
		t.Fatal(err)
	}
	// As pruneLaunchdCache and disableDaemons leave a root: no locationd.
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{}}); err != nil {
		t.Fatal(err)
	}
	if err := disableDaemons(launchdDB); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(daemon, nil, 0o755); err != nil {
		t.Fatal(err)
	}
	for _, installed := range []bool{true, true, false} {
		if !installed {
			if err := os.Remove(daemon); err != nil {
				t.Fatal(err)
			}
		}
		if err := ensureOwnJobs(root); err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		raw, _ := os.ReadFile(cache)
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		jobs := doc["LaunchDaemons"].(map[string]any)
		bridge, hasBridge := jobs[locationJobKey]
		job, hasLocationd := jobs[locationdKey].(map[string]any)
		if hasBridge != installed || hasLocationd != installed {
			t.Fatalf("installed=%t: bridge %#v, locationd %#v", installed, bridge, job)
		}
		if installed {
			if job["RunAtLoad"] != nil || job["KeepAlive"] != nil ||
				job["MachServices"].(map[string]any)["com.apple.locationd.registration"] != true {
				t.Fatalf("locationd job %#v", job)
			}
		}
		var disabled map[string]any
		raw, _ = os.ReadFile(filepath.Join(launchdDB, "disabled.plist"))
		if _, err := plist.Unmarshal(raw, &disabled); err != nil {
			t.Fatal(err)
		}
		if (disabled["com.apple.locationd"] == true) == installed {
			t.Fatalf("installed=%t: disabled.plist %#v", installed, disabled)
		}
	}
}

// `fwprep job` on a root an older fwprep pruned: chronod and the posters come back, without
// a firmware install.
func TestJobRepruneOldRoot(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	db := filepath.Join(root, "private/var/db/com.apple.xpc.launchd")
	for _, d := range []string{xpc, db} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	const chronodKey = "/System/Library/LaunchDaemons/com.apple.chronod.plist"
	const poster = "/System/Library/ExtensionKit/Extensions/CollectionsPoster.appex"
	cache := filepath.Join(xpc, "launchd.plist")
	if err := writePlist(cache+".orig", map[string]any{
		"LaunchDaemons": map[string]any{chronodKey: map[string]any{
			"Label": "com.apple.chronod", "RunAtLoad": true,
			"MachServices": map[string]any{"com.apple.chronoservices": true}}},
		"AppExtensions": map[string]any{poster: map[string]any{}},
	}); err != nil {
		t.Fatal(err)
	}
	// As the older prune left it.
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{}, "AppExtensions": map[string]any{}}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(xpc, ".launchd.pruned"), []byte("p1-2-v3\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(db, "disabled.plist"), map[string]any{"com.apple.chronod": true}); err != nil {
		t.Fatal(err)
	}
	if err := jobCmd([]string{"-root", root}); err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	raw, _ := os.ReadFile(cache)
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	job, ok := doc["LaunchDaemons"].(map[string]any)[chronodKey].(map[string]any)
	if !ok || job["RunAtLoad"] != nil || job["MachServices"] == nil {
		t.Errorf("chronod job = %#v, want on demand", job)
	}
	if doc["LaunchDaemons"].(map[string]any)[installerJobKey] == nil {
		t.Error("installer job missing")
	}
	if _, ok := doc["AppExtensions"].(map[string]any)[poster]; !ok {
		t.Error("poster extension still pruned")
	}
	var disabled map[string]any
	raw, _ = os.ReadFile(filepath.Join(db, "disabled.plist"))
	if _, err := plist.Unmarshal(raw, &disabled); err != nil {
		t.Fatal(err)
	}
	if _, ok := disabled["com.apple.chronod"]; ok {
		t.Error("chronod still in disabled.plist")
	}
	if b, _ := os.ReadFile(filepath.Join(xpc, ".launchd.pruned")); string(b) != launchdPruneVersion {
		t.Errorf("stamp = %q", b)
	}
}

func TestClipboardJob(t *testing.T) {
	root := t.TempDir()
	cache := filepath.Join(root, "System/Library/xpc/launchd.plist")
	daemon := filepath.Join(root, "usr/libexec/idroid-pasteboardd")
	for _, file := range []string{cache, daemon} {
		if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{}}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(daemon, nil, 0o755); err != nil {
		t.Fatal(err)
	}
	for _, installed := range []bool{true, true, false, false} {
		if !installed {
			os.Remove(daemon)
		}
		if err := ensureOwnJobs(root); err != nil {
			t.Fatal(err)
		}
		raw, err := os.ReadFile(cache)
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		job, ok := doc["LaunchDaemons"].(map[string]any)[clipboardJobKey]
		if ok != installed || (installed && !reflect.DeepEqual(job, clipboardJob())) {
			t.Fatalf("installed=%t: clipboard job %#v", installed, job)
		}
	}
}

func TestCameraProbeJob(t *testing.T) {
	root := t.TempDir()
	cache := filepath.Join(root, "System/Library/xpc/launchd.plist")
	probe := filepath.Join(root, "usr/libexec/idroid-camprobe")
	for _, file := range []string{cache, probe} {
		if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{}}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(probe, nil, 0o755); err != nil {
		t.Fatal(err)
	}
	for _, installed := range []bool{true, true, false} {
		if !installed {
			if err := os.Remove(probe); err != nil {
				t.Fatal(err)
			}
		}
		if err := ensureOwnJobs(root); err != nil {
			t.Fatal(err)
		}
		raw, err := os.ReadFile(cache)
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		job, ok := doc["LaunchDaemons"].(map[string]any)[cameraProbeJobKey]
		if ok != installed || (installed && !reflect.DeepEqual(job, cameraProbeJob())) {
			t.Fatalf("installed=%t: probe job %#v", installed, job)
		}
	}
}

func TestHostdJob(t *testing.T) {
	root := t.TempDir()
	cache := filepath.Join(root, "System/Library/xpc/launchd.plist")
	daemon := filepath.Join(root, "usr/libexec/idroid-hostd")
	for _, file := range []string{cache, daemon} {
		if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{}}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(daemon, nil, 0o755); err != nil {
		t.Fatal(err)
	}
	for _, installed := range []bool{true, true, false, false} {
		if !installed {
			os.Remove(daemon)
		}
		if err := ensureOwnJobs(root); err != nil {
			t.Fatal(err)
		}
		raw, err := os.ReadFile(cache)
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		job, ok := doc["LaunchDaemons"].(map[string]any)[hostdJobKey]
		if ok != installed || (installed && !reflect.DeepEqual(job, hostdJob())) {
			t.Fatalf("installed=%t: hostd job %#v", installed, job)
		}
	}
}
