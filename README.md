# DriveBridge

Standalone Android file-transfer manager. It is independent of InWorking and any other project.

## Current first milestone
- Choose source and destination using Android's Storage Access Framework (SAF).
- Persist access grants when the provider supports it.
- Browse the selected source folder.
- Select individual entries or all entries.
- Recursively copy folders and files using streaming I/O (256 KiB buffer).
- Show byte progress and allow cooperative cancellation.
- Avoid overwriting existing destination entries by generating a unique name.
- Compare source and destination file lengths when the provider reports them.

## Important compatibility note
External drive formats are exposed to apps through Android's document-provider layer. Actual support for NTFS, exFAT, FAT32 and other formats depends on the Android version, device firmware, USB host support and the provider. This app does not directly mount or implement file systems. It uses the system's granted document access, which is the safest broad-compatibility starting point.

## Build
Open this folder in Android Studio (Giraffe or newer) and allow Gradle to sync. The project uses AGP 8.7.3, Gradle 8.9, Kotlin 2.0.21, JDK 17 and compile SDK 35.

## USB compatibility additions
- Monitors Android USB attach/detach events while the app is active.
- Lists USB host devices visible through `UsbManager`, including descriptor version when exposed.
- Notes whether a device exposes a USB mass-storage interface.
- Selects a conservative I/O buffer based on the reported descriptor version (1 MiB for reported USB 3.x, 512 KiB for reported USB 2.x, otherwise 256 KiB). This is a tuning heuristic, not a speed guarantee.
- Requests cancellation when a USB detach event is received.

USB-A, USB-C, Mini-USB and Micro-USB are connector shapes, not transfer protocols. Android apps generally cannot reliably identify the physical plug/cable shape. Actual operation depends on the phone's USB host capability, adapter/cable data wiring, drive power and Android's document provider. USB 3.x descriptor reporting does not prove that the full USB 3 speed was negotiated.


## USB compatibility policy
USB connector types (USB-A, USB-C, Mini-USB and Micro-USB) are physical connection details, not separate transfer modes in this app. DriveBridge does not require connector identification, a reported USB version, or a visible USB device descriptor before allowing the user to browse/select a storage location. When Android exposes a drive through the system Storage Access Framework picker, the user can select it and transfer through the document provider. Optional diagnostics may show USB host/device descriptor information, but missing or unknown information is never treated as a transfer failure. USB 2/3 descriptor values are not treated as negotiated link speed.
