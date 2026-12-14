# DriveBridge

An Android file-management and transfer project built with Kotlin and Gradle.

## Project status

- Application ID: `ir.drivebridge.app`
- Current source version: `0.4.11`
- Android namespace: `ir.drivebridge.app`
- Minimum Android SDK: 23
- Compile SDK: 35
- Target SDK: 32
- Java / Kotlin JVM target: 17
- Android Gradle Plugin: 8.7.3
- Kotlin Android plugin: 2.0.21
- Gradle distribution: 8.9

> Build status: **Not verified in this packaging step.** The project must be built with Android SDK and Gradle installed, then tested on a real Android device.

## Open the project

1. Download and extract this repository.
2. Open the extracted `DriveBridge` folder in Android Studio (open the folder containing `settings.gradle.kts`).
3. Allow Gradle sync to complete.
4. Build using **Build > Make Project** or run `:app:assembleDebug`.

The GitHub Actions workflow also builds the debug APK on every branch push and supports manual runs.

## Repository layout

```text
DriveBridge/
├── .github/
│   └── workflows/
│       └── android.yml
├── app/
│   ├── build.gradle.kts
│   └── src/
│       └── main/
│           ├── AndroidManifest.xml
│           ├── java/
│           │   └── ir/drivebridge/app/
│           │       └── MainActivity.kt
│           └── res/
│               └── values/
│                   └── styles.xml
├── docs/
│   ├── changelog/
│   │   ├── CHANGELOG_0.4.1.txt
│   │   └── ...
│   └── REQUIREMENTS.md
├── gradle/
│   └── wrapper/
│       └── gradle-wrapper.properties
├── .gitignore
├── build.gradle.kts
├── gradle.properties
├── README.md
└── settings.gradle.kts
```

## Main locations

- `app/src/main/java/`: Kotlin/Java application source code.
- `app/src/main/res/`: Android resources such as layouts, values, drawables and icons.
- `app/src/main/AndroidManifest.xml`: application components, intent filters and permissions.
- `app/build.gradle.kts`: Android app configuration, SDK levels, version and dependencies.
- `build.gradle.kts`: root plugin versions.
- `settings.gradle.kts`: project name, modules and repository configuration.
- `gradle/wrapper/`: Gradle wrapper configuration.
- `.github/workflows/`: GitHub Actions automation.
- `docs/`: project requirements and version history.

## Build

From the repository root, with Android SDK and Gradle 8.9 available:

```bash
gradle :app:assembleDebug
```

The expected debug APK location is:

```text
app/build/outputs/apk/debug/app-debug.apk
```

## Notes

- The Android source tree remains in the conventional Gradle location under `app/src/main`.
- Existing source files and project identity have been retained; this package reorganizes repository documentation and adds repository housekeeping.
- No application feature or permission has been added as part of this folder-structure change.
