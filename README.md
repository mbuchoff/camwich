# Camwich

Camwich is a two-phone Android camera and remote for Android 15 and later. A linked session keeps running when either screen locks. To end a session, swipe Camwich away in Recents or use **Stop** in its notification.

## Build and install

Install JDK 17 and the Android SDK for API 36. Set `JAVA_HOME` and `ANDROID_HOME` to those installations.

```sh
./gradlew test assembleDebug assembleRelease
adb -s SERIAL install -r app/build/outputs/apk/release/app-release.apk
```

Both variants use the key in `../.signing/keystore.properties` when present. Set `CAMWICH_SIGNING_DIR` to that directory when building from a separate Git worktree. The properties file takes `storeFile` (relative to its own directory), `storePassword`, `keyAlias`, and `keyPassword`. Otherwise both variants use the building machine's Android debug key. Keep a private backup of the keystore and passwords. Installing an APK with a different signing key requires removing the old app and pairing again.

Install the repository's history check as a Git hook before pushing.

```sh
ln -s ../../tools/prepush-check.sh .git/hooks/pre-push
```

## Use two phones

Open Camwich on both phones, allow nearby devices, then touch the phones together. The phone that reads the tap becomes the remote. The camera phone asks for camera and microphone access once the two phones link. The same two phones reconnect automatically. **Swap** changes which phone records without changing the Wi‑Fi Direct host. You can start or stop recording from either phone while linked.

When a phone is unlinked, you can tap from the pairing prompt, **Clips**, or **Replay**. If you tap with a different phone, the new remote can browse the camera phone's existing Camwich clips.

Videos are saved on the camera phone in **Movies/Camwich**. Manage them in Photos or Files. Camwich can list clips it owns. After a reinstall, older clips may still appear in Photos even though Camwich no longer owns them. The remote keeps recent copies in its cache and uses a temporary copy for a clip too large to cache. When a recording is interrupted by a killed process, Camwich removes the unfinished item the next time it opens.

Replay opens when a routine ends while the remote is showing Live. The **Replay** shortcut opens the current camera phone's latest clip. After **Swap**, **Clips** includes both phones' libraries. Clips are listed in MediaStore insertion order, newest first. Each row shows the camera phone's time when **REC** was pressed locally or received from the remote. Older clips without that timestamp show the saved item's time.

Step forward or backward one frame or hold a frame control to repeat. Pinch and pan to inspect the image, then double-tap to reset. Sound is available at 1× after the full clip arrives.

## Known limitations

When the Pixel 7's screen turns off while filming, the recording may skip about a tenth of a second of video once. Letting the camera phone's screen turn off before pressing **REC** on the remote should avoid the skip.

Camwich clears old Wi-Fi Direct groups named `DIRECT-xx-Camwich` on this phone. If another app uses that naming pattern, Camwich can leave its group too.

A new pair can rarely draw the Wi-Fi Direct name of a previous pair whose group is still active. If the new phones cannot connect after pairing, stop Camwich and reopen it to clear the old group.

## Pairing and connection

A physical tap while Camwich is on screen and unlinked is the confirmation. Pairing exchanges SHA-256 fingerprints of the phones' public keys and gives the joining phone the credentials for a dedicated Wi-Fi Direct group. Later taps between the paired phones reuse the saved credentials. All app traffic uses mutual TLS 1.3 pinned to those fingerprints, so access to the Wi-Fi Direct group alone does not grant access to Camwich.

The phone that was the camera at pairing time remains the Wi-Fi Direct host and TLS server until the pair is replaced. Both phones run a foreground service to keep the session available when either screen locks.

For development, `tools/tap-relay.py READER_SERIAL CARD_SERIAL` relays the app's NFC exchange between two foreground debug builds. Set `ADB` if adb is outside your path. The tool reports whether the reply carried credentials without printing their values.

The earlier local prototype uses a different NFC application ID and cannot pair with Camwich.
