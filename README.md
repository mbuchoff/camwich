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
