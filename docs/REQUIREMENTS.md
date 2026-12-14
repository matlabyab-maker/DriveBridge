DriveBridge — requirements and delivery ledger
Version: 0.4.9
Base archive: DriveBridge 0.4.8 source package.
Build status: NOT VERIFIED (Android SDK/Gradle build not run in this environment).

ADDED IN 0.4.7 SOURCE (BUILD NOT YET VERIFIED)
- Last Project now searches the selected source tree for the most recently modified/created detectable project folder and opens that folder, rather than returning to the source root. It recognizes common Android/Gradle, Maven, Node/web, Rust, Go, Python, C/C++ and repository markers, plus source-file combinations. It scans asynchronously with bounded depth/directory count. If no project folder is detected, it reports that clearly.
- Project recency is estimated from the newest lastModified timestamp available on the folder and its descendants. Android Storage Access Framework providers may not expose true creation time or reliable folder modification time; therefore this is best-effort and not a guaranteed creation-time ordering.
- Last Project clears active filters and restores a navigable folder path when the provider allows traversal.

RETAINED FROM 0.4.6
- System/configuration and hidden files have dedicated glyphs and pale green backgrounds.
- Folder glyphs are inferred from the most frequent recognized immediate child-file category; user-selected folder icons override automatic icons.
- Bottom quick-navigation buttons are English: Last Project and Last Modified.
- Transfer-speed optimization remains a continuing priority; measure throughput while preserving data integrity and reliability.
- All previous features and release limitations remain in force.

BUILD STATUS
- Repository layout normalized for GitHub and Android Studio; Gradle assembleDebug has not been run. Device/provider testing is required, especially timestamp behavior and navigation on SAF-backed external storage.


ADDED IN 0.4.8 — RESPONSIVENESS / RENDER PERFORMANCE
- Display directory contents incrementally in pages of 80 items; provide an English Load More control without dropping or hiding the remaining items.
- Never enumerate a folder or decode a full-size image synchronously from renderEntries/UI callbacks.
- Infer folder icons asynchronously and cache the result; custom folder icons retain priority.
- Decode grid thumbnails on background workers and apply them only if the target view still represents the same document.
- Keep thumbnail/icon work isolated from the primary directory/transfer worker.
- Required validation: test directories with 100, 1,000 and 5,000 entries; test grid/list switching, rapid folder navigation, USB storage and SAF providers; profile frame time, memory and transfer throughput.
- Build and device verification remain pending; this source change is not a claim that the reported freeze is fully resolved on every Android device/provider.


[0.4.9 - Responsive multi-column layout]
- The file browser defaults to Grid View and provides always-visible Grid View and List View controls.
- Grid View uses a responsive column count based on available screen width (2 to 6 columns).
- Grid cards preserve file/folder icons, thumbnails, selection, and long-press selection behavior.
- List View remains available as an alternative; the existing Tools toggle is retained.


## Repository organization update
- Versioned change logs are stored under `docs/changelog/`.
- The requirements and delivery ledger is stored at `docs/REQUIREMENTS.md`.
- Android source and resources remain in the standard Gradle module path `app/src/main/`.
- Root Gradle settings/build files and `.github/workflows/` remain at repository root.
- Added a root `.gitignore` for Gradle outputs, local Android Studio settings and local signing secrets.
- This is a repository-layout and documentation organization change; it does not claim to implement additional Android runtime features.


## Full-screen repository layout update
- All operational buttons are confined to two fixed horizontal toolbars: one at the top edge and one at the bottom edge.
- The repository/file/folder browser occupies the entire remaining center area and is the primary scrollable region.
- Top and bottom toolbars remain fixed while the center listing scrolls.
- Removed the separate source/destination, USB, selection, view-mode and transfer control panels from the central workspace; their actions are available from the fixed toolbars.
- Visible toolbar button labels use English.
- This layout change has not yet been compiled or device-tested.


## 0.4.11 build-error correction
- Corrected the unresolved `ScrollView.LayoutParams` Kotlin reference by using `FrameLayout.LayoutParams` for the ScrollView child.
- This is a source-level correction for the reported `:app:compileDebugKotlin` error; a successful Gradle build is not claimed until CI confirms it.


## 0.4.12 crash correction
- Fixed the startup crash caused by `refreshLabels()` accessing `sourceLabel` and `destinationLabel` after those views were removed from the full-screen layout.
- Source and destination names now update the existing visible path label.
- Runtime verification is still pending.


## 0.4.13 startup diagnostics
- Startup initialization is guarded and failures are recorded to app-private diagnostic text files.
- Fatal uncaught exceptions are recorded before the default Android crash handler runs.
- Runtime launch verification remains pending; diagnostic instrumentation does not replace analysis of the original Logcat stack trace.


## 0.4.14 — Android access manager and storage capacity

IMPLEMENTED IN SOURCE
- Tools > Android Access Manager reports and opens Android settings for Usage Access, Install Unknown Apps, and Modify System Settings. Special permissions remain user-granted by Android; the app does not silently grant them.
- Usage Access is consumed by an optional 24-hour foreground-usage report.
- Install Unknown Apps is consumed by an APK installation handoff for a selected APK, after checking the per-app installation permission.
- Modify System Settings is consumed by an optional system brightness control, after checking the special access.
- SAF remains the user-consented mechanism for selecting internal storage and USB/external folders. USB attach/detach monitoring remains active.
- Added an internal storage card modeled on the supplied reference: total, used, available and a proportional teal used-space / light-gray free-space bar.

NOT IMPLEMENTED / PLATFORM LIMITS
- Android does not allow DriveBridge to silently grant Usage Access, Install Unknown Apps, or Modify System Settings. The user must approve each in system Settings.
- SAF-selected external/USB volume capacity is not yet shown in the same capacity card; the current card measures internal device storage only.
- Contacts, phone, camera, microphone and unrelated app permissions shown in the screenshots are not requested because the current file-manager workflow has no justified use for them.

BUILD / TEST STATUS
- Gradle assembleDebug was attempted but could not run because the environment has no `gradle` executable or configured Android SDK. Compilation and real-device permission/USB testing remain required.


## 0.4.15 — Internal storage startup and fixed four-column grid

IMPLEMENTED IN SOURCE
- On first launch, if no source storage tree has been authorized yet, DriveBridge opens Android's folder picker and requests the primary internal-storage root as its initial location where supported. The user must approve the SAF permission.
- The selected source and destination trees and current browsing folder are saved in app preferences and restored after app restarts, provided Android's persisted URI permission remains valid.
- If a valid source tree is already saved, startup loads the last browsed folder directly.
- Grid View remains the default and is fixed to exactly four columns on all screen widths. List View remains available.

NOT IMPLEMENTED / PLATFORM LIMITS
- Android versions and document providers may ignore the requested initial picker URI or prevent selection of the internal-storage root. In that case, the user must select the broadest permitted internal-storage folder. DriveBridge does not bypass Android storage restrictions.
- Automatic recovery after the user revokes the persisted SAF permission is not yet implemented; the user will need to select the source again.

BUILD / TEST STATUS
- Source updated to version 0.4.15. Gradle assembleDebug was not run because this environment has no Gradle executable or configured Android SDK. Device validation remains pending.


## Folder navigation responsiveness (0.4.16)
Opening and returning from folders must not block the interface or wait behind file transfers.
Use a dedicated background navigation executor, display cached listings immediately when available,
ignore stale results from previous navigation requests, and avoid redundant SAF metadata/child-folder
queries during rendering. Target: immediate navigation feedback and progressive/fast listing;
actual cold-load speed remains dependent on the Android SAF storage provider.
