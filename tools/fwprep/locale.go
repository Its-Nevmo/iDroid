// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"

	"github.com/blacktop/go-plist"
)

// The app runs `fwprep locale` before each boot with Android's settings, so that iOS keeps
// this device's time zone, language, region and clock format: prepareData leaves UTC and
// en-US. Each setting is written only when Android's has changed since it was last written
// (localeStamp), so a choice made in iOS's own Settings stays until Android's changes.

const localeStamp = "private/var/idroid/locale.json"

type localeSettings struct {
	TimeZone  string   `json:"timezone,omitempty"`
	Locale    string   `json:"locale,omitempty"`
	Languages []string `json:"languages,omitempty"`
	Hour24    string   `json:"hour24,omitempty"` // "yes", "no", "": as the locale has it
	Dark      string   `json:"dark,omitempty"`   // "yes", "no", "": not said
	// Accessibility, from Android's display and accessibility settings.
	TextSize     string `json:"textsize,omitempty"`     // a UIContentSizeCategory name; "": not said
	ReduceMotion string `json:"reducemotion,omitempty"` // "yes", "no", "": not said
	BoldText     string `json:"boldtext,omitempty"`     // "yes", "no", "": not said
	// Keyboards for Android's languages (input modes such as de_DE), added to iOS's.
	Keyboards []string `json:"keyboards,omitempty"`
}

var kbName = regexp.MustCompile(`^[a-z]{2,3}_[A-Z]{2}$`)

// textSizes are the content size categories iOS's Text Size and Larger Text settings choose
// from (UIKit's preferred content size category, as com.apple.UIKit keeps it).
var textSizes = map[string]bool{
	"UICTContentSizeCategoryXS": true, "UICTContentSizeCategoryS": true, "UICTContentSizeCategoryM": true,
	"UICTContentSizeCategoryL": true, "UICTContentSizeCategoryXL": true, "UICTContentSizeCategoryXXL": true,
	"UICTContentSizeCategoryXXXL": true, "UICTContentSizeCategoryAccessibilityM": true,
	"UICTContentSizeCategoryAccessibilityL": true, "UICTContentSizeCategoryAccessibilityXL": true,
	"UICTContentSizeCategoryAccessibilityXXL": true, "UICTContentSizeCategoryAccessibilityXXXL": true,
}

var (
	tzName   = regexp.MustCompile(`^[A-Za-z0-9_+\-]+(/[A-Za-z0-9_+\-]+)*$`)
	locName  = regexp.MustCompile(`^[A-Za-z]{2,8}([_-][A-Za-z0-9]{1,8})*(@[A-Za-z0-9=;\-]+)?$`)
	langName = regexp.MustCompile(`^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$`)
)

func (s localeSettings) valid() error {
	if s.TimeZone != "" && (!tzName.MatchString(s.TimeZone) || strings.Contains(s.TimeZone, "..")) {
		return fmt.Errorf("time zone %q", s.TimeZone)
	}
	if s.Locale != "" && !locName.MatchString(s.Locale) {
		return fmt.Errorf("locale %q", s.Locale)
	}
	for _, l := range s.Languages {
		if !langName.MatchString(l) {
			return fmt.Errorf("language %q", l)
		}
	}
	for _, k := range s.Keyboards {
		if !kbName.MatchString(k) {
			return fmt.Errorf("keyboard %q", k)
		}
	}
	if s.TextSize != "" && !textSizes[s.TextSize] {
		return fmt.Errorf("text size %q", s.TextSize)
	}
	for _, v := range []string{s.Hour24, s.Dark, s.ReduceMotion, s.BoldText} {
		if v != "" && v != "yes" && v != "no" {
			return fmt.Errorf("%q is not yes or no", v)
		}
	}
	return nil
}

// applyLocale writes what differs between want and the stamp's last, then the stamp.
func applyLocale(root string, want localeSettings) error {
	if err := want.valid(); err != nil {
		return err
	}
	var last localeSettings
	stamp := filepath.Join(root, localeStamp)
	if raw, err := os.ReadFile(stamp); err == nil {
		json.Unmarshal(raw, &last) // a bad stamp: everything is written again
	}
	v := filepath.Join(root, "private/var")
	if want.TimeZone != "" && want.TimeZone != last.TimeZone {
		// The zone's file where the root has it: /usr/share/zoneinfo (a link into the Data
		// volume's time zone data on a phone, which a restore makes and this root may lack),
		// else the system volume's own copy. A zone the root has nowhere keeps what is there.
		target := ""
		for _, dir := range []string{"/usr/share/zoneinfo/", "/usr/share/zoneinfo.default/"} {
			if guestFile(root, dir+want.TimeZone) {
				target = dir + want.TimeZone
				break
			}
		}
		if target == "" {
			fmt.Fprintf(os.Stderr, "fwprep locale: no zone file for %s: the zone stays as it is\n", want.TimeZone)
			want.TimeZone = last.TimeZone
		} else {
			if err := os.MkdirAll(filepath.Join(v, "db/timezone"), 0o755); err != nil {
				return err
			}
			localtime := filepath.Join(v, "db/timezone/localtime")
			tmp := localtime + ".new"
			os.Remove(tmp)
			if err := os.Symlink(target, tmp); err != nil {
				return err
			}
			if err := os.Rename(tmp, localtime); err != nil {
				return err
			}
		}
	}
	global := map[string]any{}
	changed := false
	if want.Locale != "" && want.Locale != last.Locale {
		global["AppleLocale"] = want.Locale
		changed = true
	}
	if len(want.Languages) > 0 && strings.Join(want.Languages, ",") != strings.Join(last.Languages, ",") {
		langs := make([]any, len(want.Languages))
		for i, l := range want.Languages {
			langs[i] = l
		}
		global["AppleLanguages"] = langs
		changed = true
	}
	if want.Hour24 != last.Hour24 {
		global["AppleICUForce24HourTime"] = want.Hour24 == "yes"
		global["AppleICUForce12HourTime"] = want.Hour24 == "no"
		changed = true
	}
	prefs := filepath.Join(v, "mobile/Library/Preferences")
	globalPath := filepath.Join(prefs, ".GlobalPreferences.plist")
	if len(want.Keyboards) > 0 && strings.Join(want.Keyboards, ",") != strings.Join(last.Keyboards, ",") {
		// Settings > General > Keyboard > Keyboards: the ones there stay, Android's are added.
		var have []any
		if raw, err := os.ReadFile(globalPath); err == nil {
			doc := map[string]any{}
			if _, err := plist.Unmarshal(raw, &doc); err == nil {
				have, _ = doc["AppleKeyboards"].([]any)
			}
		}
		seeded := len(have) == 0
		if seeded {
			// None set yet: iOS's own defaults, which a list replaces, come first.
			have = []any{"en_US", "emoji@sw=Emoji"}
		}
		kbs := append([]any{}, have...)
		for _, k := range want.Keyboards {
			found := false
			for _, h := range have {
				if hs, ok := h.(string); ok && (hs == k || strings.HasPrefix(hs, k+"@")) {
					found = true
					break
				}
			}
			if !found {
				kbs = append(kbs, k)
			}
		}
		if seeded || len(kbs) != len(have) {
			global["AppleKeyboards"] = kbs
			global["AppleKeyboardsExpanded"] = 1
			changed = true
		}
	}
	if changed {
		if err := mergePlist(globalPath, global); err != nil {
			return err
		}
	}
	if want.Dark != "" && want.Dark != last.Dark {
		// UIKit's appearance setting (Settings > Display & Brightness): 1 light, 2 dark.
		mode := 1
		if want.Dark == "yes" {
			mode = 2
		}
		if err := mergePlist(filepath.Join(prefs, "com.apple.uikitservices.userInterfaceStyleMode.plist"),
			map[string]any{"UserInterfaceStyleMode": mode}); err != nil {
			return err
		}
	}
	if want.TextSize != "" && want.TextSize != last.TextSize {
		// Settings > Display & Brightness > Text Size, and Accessibility's Larger Text.
		if err := mergePlist(filepath.Join(prefs, "com.apple.UIKit.plist"),
			map[string]any{"UIPreferredContentSizeCategoryName": want.TextSize}); err != nil {
			return err
		}
	}
	ax := map[string]any{}
	if want.ReduceMotion != "" && want.ReduceMotion != last.ReduceMotion {
		ax["ReduceMotionEnabled"] = want.ReduceMotion == "yes"
	}
	if want.BoldText != "" && want.BoldText != last.BoldText {
		ax["EnhancedTextLegibilityEnabled"] = want.BoldText == "yes"
	}
	if len(ax) > 0 {
		if err := mergePlist(filepath.Join(prefs, "com.apple.Accessibility.plist"), ax); err != nil {
			return err
		}
	}
	if err := os.MkdirAll(filepath.Dir(stamp), 0o755); err != nil {
		return err
	}
	raw, _ := json.Marshal(want)
	return os.WriteFile(stamp, raw, 0o644)
}

// mergePlist sets keys in the dictionary plist at path (made where there is none; one that
// cannot be read is made anew), keeping its other keys.
func mergePlist(path string, keys map[string]any) error {
	doc := map[string]any{}
	if raw, err := os.ReadFile(path); err == nil {
		if _, err := plist.Unmarshal(raw, &doc); err != nil || doc == nil {
			doc = map[string]any{}
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	for k, val := range keys {
		doc[k] = val
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := writePlist(tmp, doc); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

func localeCmd(args []string) error {
	fl := flag.NewFlagSet("locale", flag.ExitOnError)
	root := fl.String("root", "", "the root")
	var s localeSettings
	fl.StringVar(&s.TimeZone, "timezone", "", "Olson time zone, e.g. America/Chicago")
	fl.StringVar(&s.Locale, "locale", "", "ICU locale, e.g. en_US")
	langs := fl.String("languages", "", "BCP 47 languages, most wanted first, comma-separated")
	fl.StringVar(&s.Hour24, "hour24", "", "yes or no: the clock's format; empty: the locale's")
	fl.StringVar(&s.Dark, "dark", "", "yes or no: dark appearance; empty: leave it")
	fl.StringVar(&s.TextSize, "textsize", "", "UIContentSizeCategory name, e.g. UICTContentSizeCategoryXL; empty: leave it")
	fl.StringVar(&s.ReduceMotion, "reducemotion", "", "yes or no: Reduce Motion; empty: leave it")
	fl.StringVar(&s.BoldText, "boldtext", "", "yes or no: Bold Text; empty: leave it")
	kbs := fl.String("keyboards", "", "input modes to add to iOS's keyboards, e.g. en_US,de_DE")
	fl.Parse(args)
	if *root == "" || fl.NArg() != 0 {
		usage()
	}
	if *langs != "" {
		s.Languages = strings.Split(*langs, ",")
	}
	if *kbs != "" {
		s.Keyboards = strings.Split(*kbs, ",")
	}
	return applyLocale(*root, s)
}

// guestFile reports whether the guest path p names a regular file in root, following links
// as iOS would: an absolute target is the root's, and /var and /etc are /private's.
func guestFile(root, p string) bool {
	for hops := 0; hops < 16; hops++ {
		parts := strings.Split(strings.TrimPrefix(p, "/"), "/")
		cur := "/"
		relinked := false
		for i, part := range parts {
			if part == "" || part == "." {
				continue
			}
			if part == ".." {
				cur = filepath.Dir(cur)
				continue
			}
			next := filepath.Join(cur, part)
			if next == "/var" || next == "/etc" || next == "/tmp" {
				next = "/private" + next
			}
			host := filepath.Join(root, next)
			fi, err := os.Lstat(host)
			if err != nil {
				return false
			}
			if fi.Mode()&os.ModeSymlink != 0 {
				t, err := os.Readlink(host)
				if err != nil {
					return false
				}
				if !strings.HasPrefix(t, "/") {
					t = filepath.Join(cur, t)
				}
				p = filepath.Join(append([]string{t}, parts[i+1:]...)...)
				relinked = true
				break
			}
			cur = next
		}
		if !relinked {
			fi, err := os.Stat(filepath.Join(root, cur))
			return err == nil && fi.Mode().IsRegular()
		}
	}
	return false
}
