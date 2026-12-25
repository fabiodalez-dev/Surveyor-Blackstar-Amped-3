# Releasing Surveyor

Releases up to 1.10.0 were debug builds: signed with a debug key, debuggable, and with the placeholder id `com.example.amped3controller`. From the next one the id is `it.fabiodalez.surveyor` and the APK is signed with a release key.

Android treats a different id as a different app. Whoever has the old one installs the new one beside it, exports the library from the old (Preset, Export), imports it in the new, and uninstalls the old. The app shows these steps while it finds the old one installed. They belong in the release notes too.

## The key, once

Create it outside the repository, and answer the password prompts yourself:

```bash
keytool -genkeypair -v -keystore ~/surveyor-release.jks -alias surveyor -keyalg RSA -keysize 4096 -validity 10000
```

Then write `keystore.properties` in the project root (ignored by git):

```properties
storeFile=/absolute/path/surveyor-release.jks
storePassword=...
keyAlias=surveyor
```

Keep a copy of the key and its password somewhere safe. If either is lost, no update can be installed over the published app.

## Each release

1. Raise `versionCode` and `versionName` in `app/build.gradle.kts`.
2. `./gradlew :app:testDebugUnitTest :app:lintDebug :app:connectedDebugAndroidTest :app:assembleRelease`
3. Check `app/build/outputs/apk/release/`: the file must be `app-release.apk`. `app-release-unsigned.apk` means the key was not found.
4. `apksigner verify --print-certs app-release.apk` must not say `CN=Android Debug`.
