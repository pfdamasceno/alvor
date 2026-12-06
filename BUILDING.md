# Building Alvor (`alvor.apk`) from Source

This guide walks through everything needed to compile **Alvor** (`com.alvor.morning`) from a clean machine into an installable Android APK (`alvor.apk`) for the **Daylight Computer (DC-1)** or any Android 10+ (API 29+) tablet or phone.

---

## 1. Prerequisites

| Requirement | Version | Notes |
| :--- | :--- | :--- |
| **Java Development Kit (JDK)** | **JDK 17** (LTS) | Required by Android Gradle Plugin `8.7.2` and Kotlin `2.0.21` (`jvmTarget = "17"`). |
| **Android SDK Platform** | **API 34** (`android-34`) | `compileSdk = 34`, `targetSdk = 34`, `minSdk = 29` (compatible with Daylight Sol:OS / Android 13 API 33). |
| **Android SDK Build-Tools** | **`34.0.0`** (or newer) | Used for resource compilation (`aapt2`), DEXing (`d8`), and APK signing (`apksigner`). |
| **Gradle** | **8.10.2** *(bundled)* | Included via `./gradlew` (`gradle/wrapper/`), so no separate Gradle install is needed. |

---

## 2. Option A: Build with Android Studio (Simplest GUI Setup)

1. Install [Android Studio](https://developer.android.com/studio) (Ladybug `2024.2.1` or newer). Android Studio bundles JDK 17+ and installs Android SDK 34 automatically.
2. Open Android Studio and select **Open**, then choose this `alvor` folder.
3. Allow Gradle Sync to finish (it will automatically create an untracked `local.properties` pointing to your Android SDK).
4. From the top menu, select **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**.
5. Your installable APK will be generated at:
   ```text
   app/build/outputs/apk/debug/app-debug.apk
   ```
   You can rename `app-debug.apk` to `alvor.apk` (or `alvor-v0.2.apk`) and copy it directly to your device or Google Drive.

---

## 3. Option B: Build from the Command Line (macOS / Linux / Windows)

### Step 1: Install JDK 17

- **macOS (Homebrew):**
  ```bash
  brew install openjdk@17
  export JAVA_HOME="$(/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home 2>/dev/null || /usr/libexec/java_home -v 17)"
  ```
- **Ubuntu / Debian:**
  ```bash
  sudo apt-get update && sudo apt-get install -y openjdk-17-jdk
  export JAVA_HOME="/usr/lib/jvm/java-17-openjdk-amd64"
  ```
- **Windows (Winget):**
  ```powershell
  winget install EclipseAdoptium.Temurin.17.JDK
  ```

Verify Java 17 is active:
```bash
java -version
```

### Step 2: Install Android Command-Line Tools & SDK 34

If you do not already have Android Studio's SDK installed:

- **macOS (Homebrew):**
  ```bash
  brew install --cask android-commandlinetools
  export ANDROID_HOME="$HOME/Library/Android/sdk"
  mkdir -p "$ANDROID_HOME"
  yes | sdkmanager --sdk_root="$ANDROID_HOME" --licenses
  sdkmanager --sdk_root="$ANDROID_HOME" "platform-tools" "platforms;android-34" "build-tools;34.0.0"
  ```

- **Linux:**
  Download Command-Line Tools from [developer.android.com/studio#command-line-tools-only](https://developer.android.com/studio#command-line-tools-only), unpack into `~/Android/Sdk/cmdline-tools/latest`, then run:
  ```bash
  export ANDROID_HOME="$HOME/Android/Sdk"
  yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses
  "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platform-tools" "platforms;android-34" "build-tools;34.0.0"
  ```

### Step 3: Point Gradle to Your Android SDK

Either export `ANDROID_HOME` in your shell (as shown above) **or** copy `local.properties.example` to `local.properties` and set `sdk.dir`:

```bash
cp local.properties.example local.properties
# Edit local.properties so sdk.dir points to your Android SDK path
```

*(Note: `local.properties` is listed in `.gitignore` and should never be committed to version control.)*

### Step 4: Compile `alvor.apk`

On **macOS / Linux**:
```bash
chmod +x ./gradlew
./gradlew assembleDebug --no-daemon
cp app/build/outputs/apk/debug/app-debug.apk app/build/outputs/apk/debug/alvor.apk
```

*(Note: When downloading a folder directly from Google Drive's web interface, Drive strips Unix executable bits—running `chmod +x ./gradlew` restores execute permission on the Gradle wrapper script.)*

On **Windows (PowerShell)**:
```powershell
.\gradlew.bat assembleDebug --no-daemon
Copy-Item app\build\outputs\apk\debug\app-debug.apk app\build\outputs\apk\debug\alvor.apk
```

---

## 4. Installing onto Daylight Computer (DC-1) or Android

### Method 1: Direct File Transfer / Google Drive (No USB cable required)
1. Upload `alvor.apk` to Google Drive or copy it via USB-C file transfer into the device's `Downloads` folder.
2. On your Daylight DC-1, open **Files** (or Drive) and tap `alvor.apk`.
3. Confirm installation when prompted by Android Package Installer.

### Method 2: Install via `adb` over USB-C
1. Enable **Developer options** and **USB debugging** in Android Settings on your device.
2. Connect via USB-C and run:
   ```bash
   adb devices
   adb install -r app/build/outputs/apk/debug/alvor.apk
   ```

---

## 5. Building a Signed Release APK (Optional for Public Distribution)

`assembleDebug` produces a complete, self-signed APK ready to sideload on personal devices or share with testers. If you want to publish signed updates under your own cryptographic key so users can install new versions over old ones across different build machines:

1. Generate a private keystore (keep `.jks` outside the repository!):
   ```bash
   keytool -genkeypair -v \
     -keystore ~/alvor-release-key.jks \
     -keyalg RSA -keysize 2048 -validity 10000 \
     -alias alvor
   ```
2. Build an unsigned release APK with R8 shrinking enabled (`isMinifyEnabled = true` in `app/build.gradle.kts`), then zipalign and sign it with `apksigner`:
   ```bash
   ./gradlew assembleRelease --no-daemon

   "$ANDROID_HOME/build-tools/34.0.0/zipalign" -v -p 4 \
     app/build/outputs/apk/release/app-release-unsigned.apk \
     app/build/outputs/apk/release/alvor-release-aligned.apk

   "$ANDROID_HOME/build-tools/34.0.0/apksigner" sign \
     --ks ~/alvor-release-key.jks \
     --out app/build/outputs/apk/release/alvor-release.apk \
     app/build/outputs/apk/release/alvor-release-aligned.apk
   ```

---

## 6. Security & Zero-Secret Verification Checklist

Before distributing any built APK, verify signature integrity, manifest backup locks, and zero embedded credentials:

```bash
# 1. Verify APK Signature Scheme v2+
"$ANDROID_HOME/build-tools/34.0.0/apksigner" verify --verbose app/build/outputs/apk/debug/alvor.apk

# 2. Verify allowBackup=false and usesCleartextTraffic=false in compiled binary AndroidManifest.xml
"$ANDROID_HOME/build-tools/34.0.0/aapt2" dump xmltree app/build/outputs/apk/debug/alvor.apk \
  --file AndroidManifest.xml | grep -E "allowBackup|usesCleartextTraffic|versionName|package="

# 3. Scan compiled APK entries to ensure zero embedded API keys (AIza...) or ?key= query leaks
python3 -c '
import zipfile, re
with zipfile.ZipFile("app/build/outputs/apk/debug/alvor.apk") as zf:
    for name in zf.namelist():
        blob = zf.read(name)
        assert not re.search(rb"AIza[0-9A-Za-z_\-]{20,}", blob), f"Key found in {name}!"
        assert not re.search(rb"[?&]key=", blob), f"Query key param found in {name}!"
print("Verified: zero embedded API keys or URL query key parameters.")
'
```
