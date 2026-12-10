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
	want := localeSettings{Locale: "en_US", Languages: []string{"en-US", "de-DE"}, Hour24: "yes", Dark: "yes",
		TextSize: "UICTContentSizeCategoryXL", ReduceMotion: "yes", BoldText: "no",
		Keyboards: []string{"en_US", "de_DE"}}
	if err := applyLocale(root, want); err != nil {
		t.Fatal(err)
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
	for _, s := range []localeSettings{{Locale: "en US"},
		{Languages: []string{"en-US", "x;y"}}, {Hour24: "maybe"}, {TextSize: "huge"}, {BoldText: "1"}, {Keyboards: []string{"de-DE"}}} {
		if err := applyLocale(t.TempDir(), s); err == nil {
			t.Errorf("%#v accepted", s)
		}
	}
}
