norn#512 fixture: Android accessibility bounds of a row partly cut by its scroll container.

Captured 2026-12-07 ~21:54 UTC by norn (developer agent).
Device: smithr lease 32ccbd96-2f7e-472a-9e3a-d93f6723fff9 (prognathodon:android:smithr-android-kaun),
  emulated Nexus 5, 1080x1920, Android API 28, x86_64, emulator 37.1.11. Lease released (DELETE -> 204).
App: stock Settings (com.android.settings), top-level list.

Commands:
  adb shell am start -a android.settings.SETTINGS
  adb shell input swipe 540 1400 540 1050 600   (no visible scroll resulted; the bottom row already straddled the edge)
  adb shell uiautomator dump /sdcard/h.xml ; adb pull /sdcard/h.xml android-clipped-row.xml
  adb exec-out screencap -p > android-clipped-row.png

Scroll container (RecyclerView, scrollable="true"): [0,312][1080,1776]

Straddling row "Sound" (bottom edge), CLIPPED:
  row        [0,1650][1080,1776]  height 126 (full row = 216)
  icon       [54,1704][162,1776]  height 72  (full = 108)
  text block [216,1697][1080,1776] height 79 (full = 122)
  "Sound"    [216,1697][352,1762] height 65 (fully visible, matches siblings)
  summary "Volume, vibration, Do Not Disturb" [216,1762][884,1776] height 14 (full = 57)
Fully visible sibling "Display": row [0,1434][1080,1650] height 216; summary [216,1546][750,1603] height 57.
Top edge also clipped: suggestion card [0,312][1080,570] etc. begins exactly at the container top 312.
