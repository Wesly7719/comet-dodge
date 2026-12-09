# Comet Dodge

A simple one-finger Android arcade game: drag to steer a comet through falling rocks and grab stars for bonus points. Plain Java on a `SurfaceView`, no game engine and no third-party libraries.

- Package: `com.wesly7719.cometdodge` (this can't be changed after the first Play upload)
- minSdk 26 (Android 8.0), targetSdk 36 (Android 16, the Play requirement for 2026)

## Build

**On GitHub (no setup needed):** every push to `main` runs `.github/workflows/build.yml`. Open the run under the Actions tab and download:
- `comet-dodge-debug-apk`: install it on your phone to play-test and take screenshots
- `comet-dodge-release-aab`: the file you upload to Google Play (signed once the secrets below are set)

**On your computer:** open the folder in Android Studio, or run `./gradlew assembleDebug bundleRelease`.

## Release to Google Play

### 1. Create your upload key (once, keep it safe forever)
On a computer with Java or Android Studio installed:

```
keytool -genkeypair -v -keystore upload.jks -alias upload -keyalg RSA -keysize 2048 -validity 10000
```

Pick a strong password and store `upload.jks` and the password in a password manager. Never commit it. Google Play App Signing holds the real app signing key, so if you lose this upload key you can ask Google to reset it, but it's a hassle.

### 2. Let GitHub sign the release build
In the repo: Settings → Secrets and variables → Actions → New repository secret. Add four secrets:

| Secret | Value |
|---|---|
| `CD_KEYSTORE_BASE64` | output of `base64 -w0 upload.jks` (macOS: `base64 -i upload.jks`) |
| `CD_KEYSTORE_PASSWORD` | the keystore password |
| `CD_KEY_ALIAS` | `upload` |
| `CD_KEY_PASSWORD` | the key password (same as the keystore password if you didn't set a separate one) |

Then run the Build workflow again (Actions → Build → Run workflow) and download `comet-dodge-release-aab`.

To sign locally instead, create `keystore.properties` in the project root (it is git-ignored):

```
storeFile=upload.jks
storePassword=...
keyAlias=upload
keyPassword=...
```

### 3. Google Play Console
1. Sign up at https://play.google.com/console (one-time $25 fee, identity verification can take a few days).
2. **Create app** → name "Comet Dodge", type Game, Free.
3. **App content**: fill in privacy policy, ads, content rating, target audience and data safety. Answers are in `store/listing.md`. Host `store/privacy-policy.md` somewhere public (GitHub Pages works) and paste the link.
4. **Main store listing**: copy text from `store/listing.md`, upload `store/icon-512.png`, `store/feature-graphic-1024x500.png` and at least 2 phone screenshots.
5. **Testing → Closed testing**: create a track, upload the `.aab`, add testers by email.
   New personal developer accounts must run a closed test with **at least 12 testers opted in for 14 days in a row** before they can apply for production access. Organization accounts skip this.
6. After the 14 days, **Apply for production** from the Dashboard, then create a production release with the same (or a newer) AAB.

### Releasing an update
Bump `versionCode` (by 1) and `versionName` in `app/build.gradle`, push, and upload the new AAB.
