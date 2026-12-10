# Comet Dodge

A simple one-finger Android arcade game: drag to steer a comet through falling rocks and grab stars for bonus points. Plain Java on a `SurfaceView`, no game engine. Ads via Google AdMob (banner on menu screens, optional rewarded video for a second life), with Google's consent prompt for EU/UK players. Online Versus over Firebase Realtime Database (no game server to run). Solo play runs fine offline; ads just don't show.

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

### 4. Real AdMob ads
Until you do this, every build shows Google's **test ads**, which earn nothing.

1. Sign up at https://admob.google.com with the same Google account as Play Console.
2. **Apps → Add app** → Android → "Is the app listed on a supported app store?" choose **No** for now (link it to the Play listing after it's published).
3. Copy the **App ID** (looks like `ca-app-pub-1234567890123456~1234567890`).
4. **Ad units → Add ad unit**: create one **Banner** and one **Rewarded** unit (reward: 1, "Second life"). Copy both ad unit IDs (they contain a `/`).
5. **Privacy & messaging → GDPR**: create a consent message for the app and publish it. The game already shows it to EU/UK players.
6. Add three GitHub secrets: `ADMOB_APP_ID`, `ADMOB_BANNER_ID`, `ADMOB_REWARDED_ID`. The release AAB then uses your real ids; the debug APK always keeps test ids so you never tap your own real ads (that can get an AdMob account banned).
7. Set up **app-ads.txt**: AdMob shows a one-line snippet. It must be served at the root of the website listed as your developer website in Play Console (for example a free GitHub Pages site).

Payments: AdMob pays monthly once your balance passes the payout threshold, after you add payment details and pass tax/identity checks in AdMob → Payments.

### 5. Turn on Online Versus (Firebase, free)
Until this is done, tapping ONLINE VERSUS just says online play isn't set up.

1. Go to https://console.firebase.google.com → **Create a project** (name it "Comet Dodge"; Google Analytics is not needed).
2. **Build → Authentication → Get started → Sign-in method** → enable **Anonymous**.
3. **Build → Realtime Database → Create database** → pick a location near your players → start in **locked mode**.
4. In the database's **Rules** tab, paste the contents of `database.rules.json` from this repo and click **Publish**.
5. **Project settings (gear) → General → Your apps → Add app → Android**. Package name: `com.wesly7719.cometdodge`. Download nothing; just finish the steps.
6. From that same page copy these values into GitHub secrets (Settings → Secrets and variables → Actions):

| Secret | Where to find it |
|---|---|
| `FIREBASE_API_KEY` | Project settings → General → Web API key |
| `FIREBASE_APP_ID` | Your apps → Android app → App ID (starts with `1:`) |
| `FIREBASE_PROJECT_ID` | Project settings → General → Project ID |
| `FIREBASE_DATABASE_URL` | Realtime Database → Data tab, the URL at the top (ends in `firebasedatabase.app` or `firebaseio.com`) |

7. Run the Build workflow again. Install the new APK on two phones and tap ONLINE VERSUS on both.

The free Spark plan allows 100 players connected at once and 10 GB of downloads a month, plenty to start. If the game takes off, switch to the pay-as-you-go Blaze plan.

### Releasing an update
Bump `versionCode` (by 1) and `versionName` in `app/build.gradle`, push, and upload the new AAB.
