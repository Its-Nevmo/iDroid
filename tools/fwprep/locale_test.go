// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/blacktop/go-plist"
)

func readDict(t *testing.T, path string) map[string]any {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	doc := map[string]any{}
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	return doc
}

func TestApplyLocale(t *testing.T) {
	root := t.TempDir()
	prefs := filepath.Join(root, "private/var/mobile/Library/Preferences")
	global := filepath.Join(prefs, ".GlobalPreferences.plist")
	if err := os.MkdirAll(prefs, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(global, map[string]any{"Other": "kept"}); err != nil {
		t.Fatal(err)
	}
	zones := filepath.Join(root, "usr/share/zoneinfo.default/America")
	if err := os.MkdirAll(zones, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(zones, "Chicago"), []byte("TZif"), 0o644); err != nil {
		t.Fatal(err)
	}
	// As a phone has it: /usr/share/zoneinfo -> the Data volume's data, which this root lacks.
	if err := os.Symlink("/var/db/timezone/zoneinfo", filepath.Join(root, "usr/share/zoneinfo")); err != nil {
		t.Fatal(err)
	}
	want := localeSettings{TimeZone: "America/Chicago", Locale: "en_US", Languages: []string{"en-US", "de-DE"}, Hour24: "yes", Dark: "yes",
		TextSize: "UICTContentSizeCategoryXL", ReduceMotion: "yes", BoldText: "no",
		Keyboards: []string{"en_US", "de_DE"}}
	if err := applyLocale(root, want); err != nil {
		t.Fatal(err)
	}
	link, err := os.Readlink(filepath.Join(root, "private/var/db/timezone/localtime"))
	if err != nil || link != "/usr/share/zoneinfo.default/America/Chicago" {
		t.Fatalf("localtime -> %q, %v", link, err)
	}
	doc := readDict(t, global)
	langs, _ := doc["AppleLanguages"].([]any)
	if doc["Other"] != "kept" || doc["AppleLocale"] != "en_US" || len(langs) != 2 || langs[1] != "de-DE" ||
		doc["AppleICUForce24HourTime"] != true || doc["AppleICUForce12HourTime"] != false {
		t.Fatalf("global preferences %#v", doc)
	}
	style := readDict(t, filepath.Join(prefs, "com.apple.uikitservices.userInterfaceStyleMode.plist"))
	if v, ok := style["UserInterfaceStyleMode"].(uint64); !ok || v != 2 {
		t.Fatalf("style %#v", style)
	}
	if kbs, _ := readDict(t, global)["AppleKeyboards"].([]any); len(kbs) != 3 || kbs[0] != "en_US" || kbs[1] != "emoji@sw=Emoji" || kbs[2] != "de_DE" {
		t.Fatalf("keyboards %#v", kbs)
	}
	if ui := readDict(t, filepath.Join(prefs, "com.apple.UIKit.plist")); ui["UIPreferredContentSizeCategoryName"] != "UICTContentSizeCategoryXL" {
		t.Fatalf("text size %#v", ui)
	}
	if ax := readDict(t, filepath.Join(prefs, "com.apple.Accessibility.plist")); ax["ReduceMotionEnabled"] != true ||
		ax["EnhancedTextLegibilityEnabled"] != false {
		t.Fatalf("accessibility %#v", ax)
	}

	// A change made in iOS stays while Android's settings are the same.
	if err := writePlist(global, map[string]any{"AppleLocale": "fr_FR"}); err != nil {
		t.Fatal(err)
	}
	if err := applyLocale(root, want); err != nil {
		t.Fatal(err)
	}
	if doc := readDict(t, global); doc["AppleLocale"] != "fr_FR" {
		t.Fatalf("iOS's choice overwritten: %#v", doc)
	}
	// Android's change is written.
	want.Locale = "de_DE"
	if err := applyLocale(root, want); err != nil {
		t.Fatal(err)
	}
	if doc := readDict(t, global); doc["AppleLocale"] != "de_DE" {
		t.Fatalf("Android's change not written: %#v", doc)
	}
}

func TestApplyLocaleRejects(t *testing.T) {
	for _, s := range []localeSettings{{TimeZone: "../../etc"}, {TimeZone: "/abs"}, {Locale: "en US"},
		{Languages: []string{"en-US", "x;y"}}, {Hour24: "maybe"}, {TextSize: "huge"}, {BoldText: "1"}, {Keyboards: []string{"de-DE"}}} {
		if err := applyLocale(t.TempDir(), s); err == nil {
			t.Errorf("%#v accepted", s)
		}
	}
}

func TestGuestFile(t *testing.T) {
	root := t.TempDir()
	for _, d := range []string{"private/var/db/timezone/tz/2026a/zoneinfo/Europe", "usr/share"} {
		if err := os.MkdirAll(filepath.Join(root, d), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(root, "private/var/db/timezone/tz/2026a/zoneinfo/Europe/Berlin"), nil, 0o644); err != nil {
		t.Fatal(err)
	}
	os.Symlink("/var/db/timezone/zoneinfo", filepath.Join(root, "usr/share/zoneinfo"))
	os.Symlink("tz/2026a/zoneinfo", filepath.Join(root, "private/var/db/timezone/zoneinfo"))
	if !guestFile(root, "/usr/share/zoneinfo/Europe/Berlin") {
		t.Error("Berlin not found through the links")
	}
	if guestFile(root, "/usr/share/zoneinfo/Europe/Paris") || guestFile(root, "/usr/share/zoneinfo/Europe") {
		t.Error("a missing file or a folder found")
	}
	// A loop ends.
	os.Symlink("/loop", filepath.Join(root, "loop"))
	if guestFile(root, "/loop/x") {
		t.Error("loop")
	}
}

func TestApplyLocaleNoZone(t *testing.T) {
	root := t.TempDir()
	if err := applyLocale(root, localeSettings{TimeZone: "Mars/Olympus"}); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Lstat(filepath.Join(root, "private/var/db/timezone/localtime")); !os.IsNotExist(err) {
		t.Fatalf("a zone the root lacks was linked: %v", err)
	}
}
