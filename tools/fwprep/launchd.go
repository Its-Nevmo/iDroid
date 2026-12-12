// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"

	"github.com/blacktop/go-plist"
)

// Bump whenever launchdDisabledLabels, launchdDisabledAppExtensions, or
// launchdCoreKeepLabels changes so existing roots automatically re-prune from
// launchd.plist.orig on the next `fwprep data`.
const launchdPruneVersion = "p1-2-v10-f1\n"

// Daemons disabled in /private/var/db/com.apple.xpc.launchd/disabled.plist and removed
// from /System/Library/xpc/launchd.plist. Covers hardware drivers absent on Android,
// Apple Watch/Vision companion services, always-crashing daemons, background telemetry /
// proactive / Duet schedulers, and non-essential system services (HomeKit, Siri/AI,
// cellular/telephony, iCloud/Apple ID/Store/Wallet, Find My/Health, Screen Time/MDM,
// Continuity/AirDrop, widgets/Spotlight) that no foreground iOS app depends on.
//
// Daemons whose live clients retry-loop on bootstrap_look_up or break Home Screen boot
// (bluetoothd, wifid, WirelessRadioManager, PerfPowerServices, seld, aonsensed,
// biometrickitd.pearl, mobileactivationd, manageddeviced, sleepd) are intentionally NOT here.
var launchdDisabledLabels = []string{
	// Absent SEP DRM, IOWatchdog, NVMe panic dump, CoreDevice TCP pairing.
	"com.apple.fairplayd.H2",
	"com.apple.watchdogd",
	"com.apple.DumpPanic",
	"com.apple.dt.remotepairingdeviced",

	// Apple Watch / Vision / companion sync (includes crash-looping replicatord).
	"com.apple.nanoprefsyncd.2",
	"com.apple.wcd",
	"com.apple.pairedsyncd",
	"com.apple.bulletindistributord",
	"com.apple.brook.brookcompaniond",
	"com.apple.nanophone",
	"com.apple.magicswitchd.companion",
	"com.apple.companioninferenceserviced",
	"com.apple.replicatord",
	"com.apple.nanotimekitcompaniond",
	"com.apple.watchpresenced",
	"com.apple.visioncompaniond",

	// Hearing accessibility (Live Listen, hearing modes of AirPods and hearing devices): heard
	// talks to audioaccessoryd's com.apple.HearingModeService (cloudpaird, pruned below, which
	// without Bluetooth spins itself), reconnecting without pause while it is missing, and holds
	// launchd and itself busy and the interface stalled.
	"com.apple.accessibility.heard",

	// Hardware / firmware / accessory / UWB / NFC / camera ISP updaters absent on Android.
	"com.apple.iomfb_bics_daemon",
	"com.apple.iomfb_fdr_loader",
	"com.apple.mtmergeprops",
	"com.apple.batterytrapd",
	"com.apple.peakpowermanagerd",
	"com.apple.accessoryupdaterd",
	"com.apple.driverkitd",
	"com.apple.appleh13camerad",
	"com.apple.dietappleh13camerad",
	"com.apple.uarpassetmanagerd",
	"com.apple.uarpd",
	"com.apple.uarphidd",
	"com.apple.uarppersonalizationd",
	"com.apple.usbsmartcardreaderd",
	"com.apple.retimerd",
	"com.apple.ioupsd",
	"com.apple.wifiFirmwareLoader",
	"com.apple.corerepaird",
	"com.apple.sensorkitd",
	"com.apple.SensorKitALSHelper",
	"com.apple.facemetricsd",
	"com.apple.nearbyd",
	"com.apple.wirelessinsightsd",
	"com.apple.accessoryd",
	"com.apple.caraccessoryd",
	"com.apple.dockaccessoryd",
	"com.apple.nfcd",

	// OTA / crash reporters / daemons that immediately brk on unsupported host features.
	"com.apple.OTACrashCopier",
	"com.apple.mobile.softwareupdated",
	"com.apple.DumpBasebandCrash",
	"com.apple.terminusd",

	// Pure telemetry, analytics, and diagnostic uploaders.
	"com.apple.osanalytics.osanalyticshelper",
	"com.apple.osanalytics.osanalyticshelper.agent",
	"com.apple.analyticsagent",
	"com.apple.audioanalyticsd",
	"com.apple.ecosystemanalyticsd",
	"com.apple.geoanalyticsd",
	"com.apple.inputanalyticsd",
	"com.apple.wifianalyticsd",
	"com.apple.cloudtelemetryd",
	"com.apple.hangtelemetryd",
	"com.apple.libsqlite3.dbtelemetryd",
	"com.apple.usbctelemetryd",
	"com.apple.rtcreportingd",
	"com.apple.diagnosticspushd",
	"com.apple.logd_reporter",
	"com.apple.signpost.signpost_reporter",
	"com.apple.systemstats.microstackshot_periodic",
	"com.apple.nand.aspcarry",
	"com.apple.proactiveeventtrackerd",
	"com.apple.Maps.geocorrectiond",
	"com.apple.ap.adprivacyd",

	// Background Duet / proactive / AI / Fitness+ schedulers that trigger boot storms.
	"com.apple.biomed",
	"com.apple.contextstored",
	"com.apple.coreduetd",
	"com.apple.duetexpertd",
	"com.apple.suggestd",
	"com.apple.siriknowledged",
	"com.apple.modelcatalogd",
	"com.apple.modelmanagerd",
	"com.apple.visualintelligenced",
	"com.apple.spotlightknowledged",
	"com.apple.spotlightknowledged.updater",
	"com.apple.parsecd",
	"com.apple.triald",
	"com.apple.fitcore",
	"com.apple.fitcore.session",
	"com.apple.activityawardsd",
	"com.apple.activitysharingd",

	// HomeKit / Thread.
	"com.apple.homed",
	"com.apple.ThreadCommissionerService",

	// Siri / Speech / AI / MicroLocation / AppIntents.
	"com.apple.sirittsd",
	"com.apple.corespeechd",
	"com.apple.generativeexperiencesd",
	"com.apple.siriactionsd",
	"com.apple.ospredictiond",
	"com.apple.intelligentroutingd",
	"com.apple.milod",
	"com.apple.linkd",

	// Cellular / Telephony / FaceTime / iMessage / Voicemail.
	"com.apple.CommCenter",
	"com.apple.CommCenterMobileHelper",
	"com.apple.telephonyutilities.callservicesd",
	"com.apple.callverificationd",
	"com.apple.voicemail.vmd",
	"com.apple.identityservicesd",
	"com.apple.imagent",
	"com.apple.transparencyd",
	"com.apple.StatusKitAgent",
	"com.apple.sociallayerd",
	"com.apple.cmfsyncagent",

	// iCloud / Push / Apple ID / Store / TV / Books / GameCenter / Wallet / Finance.
	"com.apple.cloudd",
	"com.apple.apsd",
	"com.apple.syncdefaultsd",
	"com.apple.backupd",
	"com.apple.appleaccountd",
	"com.apple.appleidsetupd",
	"com.apple.akd",
	"com.apple.cdpd",
	"com.apple.ind",
	"com.apple.followupd",
	"com.apple.ndoagent",
	"com.apple.devicecheckd",
	"com.apple.adid",
	"com.apple.amsengagementd",
	"com.apple.amsaccountsd",
	"com.apple.appstored",
	"com.apple.itunesstored",
	"com.apple.bookassetd",
	"com.apple.jetpackassetd",
	"com.apple.watchlistd",
	"com.apple.videosubscriptionsd",
	"com.apple.gamed",
	"com.apple.gamepolicyd",
	"com.apple.passd",
	"com.apple.financed",
	"com.apple.seserviced",
	"com.apple.frauddefensed",

	// Routine / Find My / Maps Push / Health.
	"com.apple.routined",
	"com.apple.Maps.mapspushd",
	"com.apple.findmy.findmylocated",
	"com.apple.icloud.findmydeviced",
	"com.apple.icloud.searchpartyd",
	"com.apple.healthd",

	// Screen Time / Family Controls / MDM / Device Configuration.
	"com.apple.ScreenTimeAgent",
	"com.apple.ScreenTimeSettingsAgent",
	"com.apple.UsageTrackingAgent",
	"com.apple.FamilyControlsAgent",
	"com.apple.ManagedSettingsAgent",
	"com.apple.familycircled",
	"com.apple.askpermissiond",
	"com.apple.dmd",
	"com.apple.deviceconfigurationd",
	"com.apple.DeviceConfigurationAgent",
	"com.apple.appmanagedfeaturesd",

	// Continuity / CarPlay / External Accessories / OTA Assets / Telemetry / Indexers.
	"com.apple.rapportd",
	"com.apple.cloudpaird",
	"com.apple.coreservices.useractivityd",
	"com.apple.carkitd",
	"com.apple.deviceaccessd",
	"com.apple.bluetoothuserd",
	"com.apple.wifip2pd",
	"com.apple.MobileInternetSharing",
	"com.apple.mobileassetd",
	"com.apple.analyticsd",
	"com.apple.privacyaccountingd",
	"com.apple.batteryintelligenced",
	"com.apple.powerexperienced",
	"com.apple.ctkd",
	"com.apple.remoted",
	"com.apple.centaurid",
	"com.apple.networkserviceproxy",
	"com.apple.symptomsd",
	"com.apple.pfd",
	"com.apple.mediaanalysisd",

	// Widgets / Spotlight / Accessibility / Background indexers.
	"com.apple.searchd",
	"com.apple.AccessibilityUIServer",
	"com.apple.accessibility.axassetsd",
	"com.apple.corespotlightservice",
	"com.apple.spotlight.IndexAgent",
	"com.apple.siriappintentsd",
	"com.apple.remoteappintentsd",
	"com.apple.contacts.postersyncd",
	"com.apple.contacts.donation-agent",
	"com.apple.assetsd.nebulad",
}

// Daemons an earlier prune disabled that apps turned out to need: disableDaemons takes them
// out of disabled.plist again on roots that have them there.
//
//	com.apple.videocodecd: VideoToolbox's decompression sessions. Without it mediaplaybackd
//	crashes at its first video (FigXPCRemoteClientCreateSecondaryConnection on the missing
//	com.apple.coremedia.videocodecd.decompressionsession.xpc) and launchd restarts it every
//	10 s, so an app playing a video through AVPlayer waits on it: Sneaky Sasquatch's two intro
//	videos kept the screen black for about 25 s.
//	com.apple.nanoregistryd, com.apple.nanoregistrylaunchd: NanoRegistry. On the first boot of
//	a Data volume profiled sets TCC overrides while SpringBoard waits for its migration, and
//	tccd asks NanoRegistry for the paired devices: with the daemon gone tccd never answers,
//	and the boot stays on the Apple logo (issue #43).
//	com.apple.dasd: the Duet activity scheduler. PosterBoard makes its poster store (and with it
//	the Home Screen's wallpaper) in a task dasd runs: without it a new Data volume has no
//	wallpaper, ever.
//	com.apple.assistantd: Siri's daemon. Without it the Spotlight app is told again and again
//	that dictation's availability changed, and asks again each time: a processor kept busy
//	for as long as iOS runs.
//	com.apple.chronod: WidgetKit's timelines. Without it no widget has an entry to draw, and
//	the Home Screen's and Today View's widgets stay blank (the GPU is not the cause: SwiftUI's
//	RenderBox draws them on the CPU, RB_DISABLE_GPU=1). It keeps its eager RunAtLoad: see
//	launchdEagerLabels.
//	com.apple.locationd: CoreMotion's daemon. It serves apps' device motion (from the
//	device motion HID service) and tells backboardd's orientation manager which way up the
//	phone is held (from the device orientation one): without it the screen never turns with
//	the phone and the Level does not move.
//	com.apple.mobile.lockdown: lockdownd keeps the device's name (DeviceName in its
//	data_ark.plist); Settings' About > Name sets it over /var/run/lockdown.sock, the local
//	socket launchd makes for it, and without it a new name is not kept.
//	com.apple.sharingd: it also serves the share sheet's activity list (the Mach service
//	com.apple.sharing.sharesheet). Without it every app's share sheet presents empty: its
//	chrome is UIKit's, and the lookup of the service fails (issue #471).
//	com.apple.donotdisturbd: Focus. Settings' Focus pane reads the modes from its
//	com.apple.donotdisturb.service: without it the list is empty and no Focus can be set.
//	com.apple.liveactivitiesd: Live Activities (ActivityKit). The Clock's timers and alarms
//	are AlarmKit's, which alerts through a Live Activity: without it a timer that ends
//	shows nothing, and an app's activity never shows on the Lock Screen.
var launchdReenabledLabels = []string{
	"com.apple.sharingd",
	"com.apple.videocodecd",
	"com.apple.nanoregistryd",
	"com.apple.nanoregistrylaunchd",
	"com.apple.dasd",
	"com.apple.assistantd",
	"com.apple.chronod",
	"com.apple.locationd",
	"com.apple.mobile.lockdown",
	"com.apple.sharingd",
	"com.apple.donotdisturbd",
	"com.apple.liveactivitiesd",
}

// Daemons started on demand unless files/guest-off names their word (or "all"), which
// disables them as launchdDisabledLabels does: ones an app needs whose cost on a device is
// not yet known.
//
//	com.apple.photoanalysisd: the Photos library's graph. The Photos widget (PhotosReliveWidget)
//	shows the featured photos and memories it picks: with it disabled the widget never gets an
//	entry and stays on its gray placeholder bars. Word "photoanalysisd".
var launchdOptionalLabels = map[string]string{
	"com.apple.photoanalysisd": "photoanalysisd",
}

// offOptionalLabels: the launchdOptionalLabels that files/guest-off (beside root) turns off,
// sorted.
func offOptionalLabels(root string) []string {
	dir := filepath.Dir(filepath.Clean(root))
	var out []string
	for label, word := range launchdOptionalLabels {
		if guestOff(dir, word) || guestOff(dir, "all") {
			out = append(out, label)
		}
	}
	sort.Strings(out)
	return out
}

// launchdPruneStamp: what .launchd.pruned holds for a cache pruned with these labels off
// (GuestFiles.java makes the same string to see whether `fwprep job` must run).
func launchdPruneStamp(off []string) string {
	s := launchdPruneVersion
	for _, label := range off {
		s += launchdOptionalLabels[label] + "-off\n"
	}
	return s
}

// Poster (wallpaper) AppExtensions removed from launchd.plist's AppExtensions table. None:
// the wallpaper PosterBoard shows is whichever poster the Data volume has chosen, which can be
// one other than MercuryPosterExtension; with that poster's extension gone from the table the
// Home Screen has no wallpaper (and a folder's backdrop, drawn from it, is blank). Upstream
// pruned ten here (5156364) for a faster boot on its emulator: keeping them costs some boot
// time where PosterBoard starts them. The auto-removable proxy apps stay aside (data.go).
var launchdDisabledAppExtensions = []string{}

// Daemons that keep their eager RunAtLoad through the prune. A client that asks for a Mach
// service launchd only starts on demand gets an answer only if launchd can start it then;
// the ones here are asked for before anything else is running that could.
//
//	com.apple.chronod: CHSIntentReference, which every Control widget builds while SpringBoard
//	asks for its first entry (WidgetKit/ControlAction.swift:58). With chronod on demand, the
//	initializer returns nil with no error to carry - "Can't create CHSIntentReference from
//	StartTimerControlIntent: nilError" - and the widget traps at the same pc as the others:
//	CalculatorWidget, BarcodeScannerWidgetExtension, WorldClockWidget and
//	LauncherControlExtension, three rounds of four, and the Home Screen never gets an entry
//	(issue #342, a Xiaomi 15 and a Galaxy S23 Ultra with the same twelve traps).
var launchdEagerLabels = map[string]bool{
	"com.apple.chronod": true,
}

// Core system daemons whose launchd.plist definitions stay completely untouched (eager
// RunAtLoad/KeepAlive/LaunchEvents preserved). Includes hardware-adjacent daemons whose
// clients spin-loop or stall backboardd if disabled or deferred.
var launchdCoreKeepLabels = map[string]bool{
	"com.apple.SpringBoard":                    true,
	"com.apple.backboardd":                     true,
	"com.apple.runningboardd":                  true,
	"com.apple.logd":                           true,
	"com.apple.UserEventAgent-System":          true,
	"com.apple.containermanagerd":              true,
	"com.apple.configd":                        true,
	"com.apple.distnoted.xpc.daemon":           true,
	"com.apple.fseventsd":                      true,
	"com.apple.mobile.keybagd":                 true,
	"com.apple.mobile.usermanagerd":            true,
	"com.apple.MobileFileIntegrity":            true,
	"com.apple.powerd":                         true,
	"com.apple.powerexceptionsd":               true,
	"com.apple.timed":                          true,
	"com.apple.syslogd":                        true,
	"com.apple.securityd":                      true,
	"com.apple.tccd":                           true,
	"com.apple.trustd":                         true,
	"com.apple.notifyd":                        true,
	"com.apple.cfprefsd.xpc.daemon.system":     true,
	"com.apple.lsd":                            true,
	"com.apple.mDNSResponder.reloaded":         true,
	"com.apple.audiomxd":                       true,
	"com.apple.iconservices.iconservicesagent": true,
	"com.apple.pluginkit.pkd":                  true,
	"com.apple.fonts.fontservicesd":            true,
	"com.apple.filesystems.apfs_iosd":          true,
	"com.apple.ClarityBoard":                   true,
	"com.apple.checkerboard":                   true,
	"com.apple.devicerecoveryassistant":        true,
	"com.apple.dhcp6d":                         true,
	"com.apple.sntpd":                          true,
	"com.apple.bluetoothd":                     true,
	"com.apple.wifid":                          true,
	"com.apple.WirelessRadioManager":           true,
	"com.apple.PerfPowerServices":              true,
	"com.apple.seld":                           true,
	"com.apple.aonsensed":                      true,
	"dev.idroid.installd":                      true,
}

// pruneLaunchdCache rewrites /System/Library/xpc/launchd.plist (the firmware's sole job
// cache) from a preserved .orig copy: core daemons stay untouched, disabled daemons are
// removed from LaunchDaemons (so launchd never registers their MachServices or spawns them
// on demand), and all other daemons lose eager RunAtLoad/KeepAlive/LaunchEvents while
// keeping their MachServices intact so they still launch on demand.
func pruneLaunchdCache(root string) error {
	xpcDir := filepath.Join(root, "System/Library/xpc")
	cachePath := filepath.Join(xpcDir, "launchd.plist")
	origPath := cachePath + ".orig"
	stampPath := filepath.Join(xpcDir, ".launchd.pruned")
	off := offOptionalLabels(root)
	stamp := launchdPruneStamp(off)

	if _, err := os.Stat(cachePath); os.IsNotExist(err) {
		return nil
	}
	if _, err := os.Stat(origPath); err == nil {
		if b, err := os.ReadFile(stampPath); err == nil && string(b) == stamp {
			return nil
		}
	} else if os.IsNotExist(err) {
		origBytes, err := os.ReadFile(cachePath)
		if err != nil {
			return fmt.Errorf("read launchd.plist: %w", err)
		}
		tmp := origPath + ".tmp"
		if err := os.WriteFile(tmp, origBytes, 0o644); err != nil {
			return fmt.Errorf("backup launchd.plist: %w", err)
		}
		if err := os.Rename(tmp, origPath); err != nil {
			os.Remove(tmp)
			return fmt.Errorf("commit launchd.plist.orig: %w", err)
		}
	} else {
		return err
	}

	raw, err := os.ReadFile(origPath)
	if err != nil {
		return fmt.Errorf("read launchd.plist.orig: %w", err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return fmt.Errorf("unmarshal launchd.plist: %w", err)
	}

	watch := isWatch(root)
	pruneLaunchdDocFor(doc, watch, off)
	// iDroid's own jobs go into the same write: a cache made again from .orig never stands
	// without them, whatever happens after this. The stamp follows only once it is written.
	// (They are built for the phone's system.)
	if lds, ok := doc["LaunchDaemons"].(map[string]any); ok && !watch {
		if _, err := ownJobs(root, lds); err != nil {
			return err
		}
	}

	out, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return fmt.Errorf("marshal launchd.plist: %w", err)
	}
	tmp := cachePath + ".tmp"
	if err := os.WriteFile(tmp, out, 0o644); err != nil {
		return fmt.Errorf("write launchd.plist: %w", err)
	}
	if err := os.Rename(tmp, cachePath); err != nil {
		os.Remove(tmp)
		return fmt.Errorf("replace launchd.plist: %w", err)
	}
	return os.WriteFile(stampPath, []byte(stamp), 0o644)
}

// On a watch the system application is Carousel, and the daemons that keep a phone in
// touch with its watch are the watch's own: they stay.
var watchKeepLabels = map[string]bool{
	"com.apple.Carousel": true,
}
var watchOwnLabels = map[string]bool{
	"com.apple.nanoprefsyncd.2":            true,
	"com.apple.wcd":                        true,
	"com.apple.pairedsyncd":                true,
	"com.apple.bulletindistributord":       true,
	"com.apple.nanophone":                  true,
	"com.apple.companioninferenceserviced": true,
	"com.apple.nanotimekitcompaniond":      true,
	"com.apple.watchpresenced":             true,
}

// Disabled on a watch only: healthlited asserts the Mach timebase is the Apple chips' 125/3,
// and here the guest reads the host's counter, whose rate is the host's. locationd: a watch's
// registry has no motion sensors to serve (registry.go), and it was never run there.
var watchDisabledLabels = []string{
	"com.apple.healthlited",
	"com.apple.locationd",
}

// isWatch says whether the root's firmware is watchOS (SystemVersion.plist's ProductName).
func isWatch(root string) bool {
	b, err := os.ReadFile(filepath.Join(root, "System/Library/CoreServices/SystemVersion.plist"))
	if err != nil {
		return false
	}
	var sv struct{ ProductName string }
	if _, err := plist.Unmarshal(b, &sv); err != nil {
		return false
	}
	return sv.ProductName == "Watch OS"
}

// disabledLabels are the labels disabled on the root's kind of device.
func disabledLabels(watch bool) []string {
	if !watch {
		return launchdDisabledLabels
	}
	var out []string
	for _, l := range launchdDisabledLabels {
		if !watchOwnLabels[l] {
			out = append(out, l)
		}
	}
	return append(out, watchDisabledLabels...)
}

func pruneLaunchdDoc(doc map[string]any) { pruneLaunchdDocFor(doc, false, nil) }

// pruneLaunchdDocFor prunes doc for a phone or a watch; off: launchdOptionalLabels to
// disable as well.
func pruneLaunchdDocFor(doc map[string]any, watch bool, off []string) {
	if lds, ok := doc["LaunchDaemons"].(map[string]any); ok {
		disabled := map[string]bool{}
		for _, l := range disabledLabels(watch) {
			disabled[l] = true
		}
		for _, l := range off {
			disabled[l] = true
		}
		for key, rawJob := range lds {
			job, ok := rawJob.(map[string]any)
			if !ok {
				continue
			}
			label, _ := job["Label"].(string)
			if launchdCoreKeepLabels[label] || launchdEagerLabels[label] || (watch && watchKeepLabels[label]) {
				continue
			}
			if disabled[label] {
				delete(lds, key)
				continue
			}
			// Keep MachServices (and all other attributes) so user-facing daemons start on demand.
			delete(job, "RunAtLoad")
			delete(job, "KeepAlive")
			delete(job, "LaunchEvents")
		}
	}
	if appex, ok := doc["AppExtensions"].(map[string]any); ok {
		for _, key := range launchdDisabledAppExtensions {
			delete(appex, key)
		}
	}
}

// GuestFiles installs the bundled daemons in /usr/libexec before launchd starts.
const installerJobKey = "/System/Library/LaunchDaemons/dev.idroid.installd.plist"
const dnsJobKey = "/System/Library/LaunchDaemons/dev.idroid.dns.plist"
const mdnsJobKey = "/System/Library/LaunchDaemons/com.apple.mDNSResponder.plist"
const locationJobKey = "/System/Library/LaunchDaemons/dev.idroid.location.plist"
const cameraProbeJobKey = "/System/Library/LaunchDaemons/dev.idroid.camprobe.plist"

// cameraProbeJob runs the camera link's probe (guest/camera) once a boot. It exits at once
// unless the app's user has asked for a probe (docs/camera.md), so it opens no camera on its own.
func cameraProbeJob() map[string]any {
	return map[string]any{
		"Label":            "dev.idroid.camprobe",
		"ProgramArguments": []any{"/usr/libexec/idroid-camprobe"},
		"UserName":         "root",
		"RunAtLoad":        true,
		"ProcessType":      "Background",
	}
}

// ensureCameraProbe adds the probe's job where the probe is installed and takes it out where
// it is not. Reports whether it changed the jobs.
func ensureCameraProbe(root string, lds map[string]any) (bool, error) {
	_, err := os.Stat(filepath.Join(root, "usr/libexec/idroid-camprobe"))
	if err != nil && !os.IsNotExist(err) {
		return false, err
	}
	if err == nil {
		if want := cameraProbeJob(); !reflect.DeepEqual(lds[cameraProbeJobKey], want) {
			lds[cameraProbeJobKey] = want
			return true, nil
		}
		return false, nil
	}
	if lds[cameraProbeJobKey] != nil {
		delete(lds, cameraProbeJobKey)
		return true, nil
	}
	return false, nil
}

const clipboardJobKey = "/System/Library/LaunchDaemons/dev.idroid.clipboard.plist"

// clipboardJob runs the clipboard bridge (guest/clipboard) as the user whose pasteboard it is.
func clipboardJob() map[string]any {
	return map[string]any{
		"Label":            "dev.idroid.clipboard",
		"ProgramArguments": []any{"/usr/libexec/idroid-pasteboardd"},
		"UserName":         "mobile",
		"RunAtLoad":        true,
		"KeepAlive":        true,
		"ProcessType":      "Background",
	}
}

const hostdJobKey = "/System/Library/LaunchDaemons/dev.idroid.hostd.plist"

// hostdJob is the host bridges' daemon (guest/hostd): always running, as root, while the
// app carries it. What its modules say goes to hostd.log beside their files.
func hostdJob() map[string]any {
	return map[string]any{
		"Label":             "dev.idroid.hostd",
		"ProgramArguments":  []any{"/usr/libexec/idroid-hostd"},
		"UserName":          "root",
		"RunAtLoad":         true,
		"KeepAlive":         true,
		"ProcessType":       "Background",
		"StandardErrorPath": "/private/var/idroid/hostd.log",
	}
}

// ensureJob puts `job` at `key` in LaunchDaemons where `binary` is in the root, and takes it
// out where it is not. Reports whether it changed them.
func ensureJob(root string, lds map[string]any, key, binary string, job map[string]any) (bool, error) {
	_, err := os.Stat(filepath.Join(root, binary))
	if err != nil && !os.IsNotExist(err) {
		return false, err
	}
	if err == nil {
		if reflect.DeepEqual(lds[key], job) {
			return false, nil
		}
		lds[key] = job
		return true, nil
	}
	if lds[key] == nil {
		return false, nil
	}
	delete(lds, key)
	return true, nil
}

// locationd runs on demand for CoreMotion (launchdReenabledLabels, tiann/iDroid#205); the
// location bridge (guest/location) feeds it the phone's fix where the app carries the bridge.
const locationdLabel = "com.apple.locationd"

func locationJob() map[string]any {
	return map[string]any{
		"Label":            "dev.idroid.location",
		"ProgramArguments": []any{"/usr/libexec/idroid-locationd"},
		"UserName":         "root",
		"RunAtLoad":        true,
		"KeepAlive":        true,
		"ProcessType":      "Background",
	}
}

// locationdJob is the firmware's locationd job (from launchd.plist.orig, which
// pruneLaunchdCache keeps) as other daemons have theirs: started on demand, through its
// MachServices. "": the firmware has none.
func locationdJob(root string) (string, map[string]any, error) {
	raw, err := os.ReadFile(filepath.Join(root, "System/Library/xpc/launchd.plist.orig"))
	if os.IsNotExist(err) {
		return "", nil, nil
	}
	if err != nil {
		return "", nil, fmt.Errorf("read launchd.plist.orig: %w", err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return "", nil, fmt.Errorf("unmarshal launchd.plist.orig: %w", err)
	}
	lds, _ := doc["LaunchDaemons"].(map[string]any)
	for key, rawJob := range lds {
		job, ok := rawJob.(map[string]any)
		if !ok || job["Label"] != locationdLabel {
			continue
		}
		delete(job, "RunAtLoad")
		delete(job, "KeepAlive")
		delete(job, "LaunchEvents")
		return key, job, nil
	}
	return "", nil, nil
}

// ensureLocation adds the location bridge's job and locationd's to the job cache's
// LaunchDaemons where the bridge is installed, and takes both out where it is not. Reports
// whether it changed them.
func ensureLocation(root string, lds map[string]any) (bool, error) {
	_, err := os.Stat(filepath.Join(root, "usr/libexec/idroid-locationd"))
	if err != nil && !os.IsNotExist(err) {
		return false, err
	}
	installed := err == nil
	key, job, err := locationdJob(root)
	if err != nil {
		return false, err
	}
	changed := false
	if installed {
		if want := locationJob(); !reflect.DeepEqual(lds[locationJobKey], want) {
			lds[locationJobKey] = want
			changed = true
		}
		if key != "" && !reflect.DeepEqual(lds[key], job) {
			lds[key] = job
			changed = true
		}
	} else if lds[locationJobKey] != nil {
		// The bridge alone goes: locationd stays for the motion sensors.
		delete(lds, locationJobKey)
		changed = true
	}
	return changed, nil
}

func installerJob() map[string]any {
	return map[string]any{
		"Label":            "dev.idroid.installd",
		"ProgramArguments": []any{"/usr/libexec/idroid-installd"},
		"UserName":         "root",
		"RunAtLoad":        true,
		"KeepAlive":        true,
		"ProcessType":      "Background",
	}
}

// ensureOwnJobs puts iDroid's daemons into /System/Library/xpc/launchd.plist where they are
// missing or differ (`fwprep data`, and `fwprep job`, which the app runs before a boot when
// the cache lacks them: pruneLaunchdCache makes the cache again from the firmware's).
func ensureOwnJobs(root string) error {
	if isWatch(root) {
		return nil // iDroid's daemons are built for the phone's system
	}
	cachePath := filepath.Join(root, "System/Library/xpc/launchd.plist")
	raw, err := os.ReadFile(cachePath)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("read launchd.plist: %w", err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return fmt.Errorf("unmarshal launchd.plist: %w", err)
	}
	lds, ok := doc["LaunchDaemons"].(map[string]any)
	if !ok {
		return fmt.Errorf("launchd.plist has no LaunchDaemons")
	}
	changed, err := ownJobs(root, lds)
	if err != nil {
		return err
	}
	if !changed {
		return nil
	}
	out, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return fmt.Errorf("marshal launchd.plist: %w", err)
	}
	tmp := cachePath + ".tmp"
	if err := os.WriteFile(tmp, out, 0o644); err != nil {
		return fmt.Errorf("write launchd.plist: %w", err)
	}
	if err := os.Rename(tmp, cachePath); err != nil {
		os.Remove(tmp)
		return fmt.Errorf("replace launchd.plist: %w", err)
	}
	return nil
}

// ownJobs puts iDroid's jobs into a cache's LaunchDaemons as the guest daemons present ask.
// Says whether anything changed.
func ownJobs(root string, lds map[string]any) (bool, error) {
	want := installerJob()
	changed := !reflect.DeepEqual(lds[installerJobKey], want)
	lds[installerJobKey] = want
	mdns, _ := lds[mdnsJobKey].(map[string]any)
	services, _ := mdns["MachServices"].(map[string]any)
	const service = "com.apple.dnssd.service"
	_, err := os.Stat(filepath.Join(root, "usr/libexec/idroid-dns"))
	if err == nil && services != nil {
		job := map[string]any{
			"Label":            "dev.idroid.dns",
			"ProgramArguments": []any{"/usr/libexec/idroid-dns"},
			"UserName":         "mobile",
			"MachServices":     map[string]any{service: true},
			// Up from boot: DNS-SD's local socket (/var/run/mDNSResponder, tiann/iDroid#210) is
			// bound by the daemon itself, and a client that connects there first (getaddrinfo)
			// would otherwise find nothing until something asked for the Mach service.
			"RunAtLoad": true,
			"KeepAlive": true,
		}
		changed = changed || services[service] != nil || !reflect.DeepEqual(lds[dnsJobKey], job)
		delete(services, service)
		lds[dnsJobKey] = job
	} else if os.IsNotExist(err) && lds[dnsJobKey] != nil && services != nil {
		delete(lds, dnsJobKey)
		services[service] = true
		changed = true
	}
	located, err := ensureLocation(root, lds)
	if err != nil {
		return false, err
	}
	probed, err := ensureCameraProbe(root, lds)
	if err != nil {
		return false, err
	}
	_, err = os.Stat(filepath.Join(root, "usr/libexec/idroid-pasteboardd"))
	if err == nil {
		if want := clipboardJob(); !reflect.DeepEqual(lds[clipboardJobKey], want) {
			lds[clipboardJobKey] = want
			changed = true
		}
	} else if os.IsNotExist(err) {
		if lds[clipboardJobKey] != nil {
			delete(lds, clipboardJobKey)
			changed = true
		}
	} else {
		return false, err
	}
	hosted, err := ensureJob(root, lds, hostdJobKey, "usr/libexec/idroid-hostd", hostdJob())
	if err != nil {
		return false, err
	}
	return changed || located || probed || hosted, nil
}

func jobCmd(args []string) error {
	fl := flag.NewFlagSet("job", flag.ExitOnError)
	root := fl.String("root", "", "the root")
	fl.Parse(args)
	if *root == "" || fl.NArg() != 0 {
		usage()
	}
	// A root prepared by an older fwprep gets this one's daemon lists without a firmware
	// install. The disabled overrides first, then the cache, which is made again from .orig
	// with iDroid's jobs in it and stamped only once written (pruneLaunchdCache does nothing
	// where the stamp is this version): a step that fails leaves the next run to finish it.
	if err := disableDaemons(filepath.Join(*root, "private/var/db/com.apple.xpc.launchd"), isWatch(*root), offOptionalLabels(*root)); err != nil {
		return err
	}
	if err := pruneLaunchdCache(*root); err != nil {
		return err
	}
	if err := refreshWatchCachePatches(*root); err != nil {
		return err
	}
	if err := ensureOwnJobs(*root); err != nil {
		return err
	}
	// The icon store: the firmware's own code, or the bypass where files/guest-off (beside the
	// root) says "iconcache". A root without a prepared cache (tests) has nothing to patch.
	if _, err := os.Stat(rootCacheDir(*root)); err == nil {
		dir := filepath.Dir(filepath.Clean(*root))
		bypass := guestOff(dir, "iconcache") || guestOff(dir, "all") // as GuestFiles.isOff
		if err := iconPatches(*root, bypass); err != nil {
			return fmt.Errorf("icon store: %w", err)
		}
		// What the cache has now, for the app (GuestFiles: a changed word runs this again).
		mark := filepath.Join(*root, iconBypassMark)
		if bypass {
			os.MkdirAll(filepath.Dir(mark), 0o755)
			if err := os.WriteFile(mark, nil, 0o644); err != nil {
				return err
			}
		} else if err := os.Remove(mark); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	return nil
}

// iconBypassMark, in the root: the cache has the icon store's bypass (iconStoreBypass).
const iconBypassMark = "private/var/idroid/.iconcache-bypass"

// guestOff: does files/guest-off (in dir) name word, on a line of its own?
func guestOff(dir, word string) bool {
	b, err := os.ReadFile(filepath.Join(dir, "guest-off"))
	if err != nil {
		return false
	}
	for _, l := range strings.Split(string(b), "\n") {
		if strings.TrimSpace(l) == word {
			return true
		}
	}
	return false
}
