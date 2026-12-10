package com.wesly7719.cometdodge;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;

import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.rewarded.RewardedAd;
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hosts the game and its ads. Ads are optional: if consent, network or loading
 * fails, the game simply runs without them.
 */
public class MainActivity extends Activity implements GameView.AdHost {

    private GameView gameView;
    private FrameLayout bannerHolder;
    private AdView bannerView;

    private ConsentInformation consentInfo;
    private final AtomicBoolean adsStarted = new AtomicBoolean(false);

    private volatile RewardedAd rewardedAd;
    private boolean rewardedLoading;
    private boolean menuVisible = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        gameView = new GameView(this);
        root.addView(gameView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bannerHolder = new FrameLayout(this);
        root.addView(bannerHolder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        setContentView(root);

        gameView.setOnQuit(this::finish);
        gameView.setAdHost(this);
        OnlineSession online = OnlineSession.createIfConfigured(this);
        if (online != null) {
            online.setListener(gameView);
            gameView.setOnlineSession(online);
        }
        goImmersive();
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }

        gatherConsentThenStartAds();
    }

    // ---------------------------------------------------------------- consent

    private void gatherConsentThenStartAds() {
        consentInfo = UserMessagingPlatform.getConsentInformation(this);
        ConsentRequestParameters params = new ConsentRequestParameters.Builder().build();
        consentInfo.requestConsentInfoUpdate(this, params,
                () -> UserMessagingPlatform.loadAndShowConsentFormIfRequired(this, formError -> {
                    if (consentInfo.canRequestAds()) startAds();
                }),
                requestError -> {
                    // offline or consent service unavailable: use any consent from a previous run
                    if (consentInfo.canRequestAds()) startAds();
                });
        // consent from a previous session lets ads start right away
        if (consentInfo.canRequestAds()) startAds();
    }

    @Override
    public boolean isPrivacyOptionsRequired() {
        return consentInfo != null && consentInfo.getPrivacyOptionsRequirementStatus()
                == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
    }

    @Override
    public void showPrivacyOptions() {
        UserMessagingPlatform.showPrivacyOptionsForm(this, formError -> { });
    }

    // ---------------------------------------------------------------- ads

    private void startAds() {
        if (!adsStarted.compareAndSet(false, true)) return;
        new Thread(() -> {
            MobileAds.initialize(this);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                loadBanner();
                loadRewarded();
            });
        }, "ads-init").start();
    }

    @SuppressWarnings("deprecation")
    private void loadBanner() {
        bannerView = new AdView(this);
        bannerView.setAdUnitId(getString(R.string.admob_banner_id));
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int widthDp = (int) (dm.widthPixels / dm.density);
        bannerView.setAdSize(AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(this, widthDp));
        bannerHolder.addView(bannerView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL));
        bannerHolder.setVisibility(menuVisible ? View.VISIBLE : View.GONE);
        bannerView.loadAd(new AdRequest.Builder().build());
    }

    private void loadRewarded() {
        if (rewardedLoading || rewardedAd != null || !adsStarted.get()) return;
        rewardedLoading = true;
        RewardedAd.load(this, getString(R.string.admob_rewarded_id), new AdRequest.Builder().build(),
                new RewardedAdLoadCallback() {
                    @Override
                    public void onAdLoaded(RewardedAd ad) {
                        rewardedLoading = false;
                        rewardedAd = ad;
                    }

                    @Override
                    public void onAdFailedToLoad(LoadAdError error) {
                        // no network or no fill: the revive button stays hidden
                        rewardedLoading = false;
                        rewardedAd = null;
                    }
                });
    }

    @Override
    public void onMenuVisible(boolean visible) {
        menuVisible = visible;
        bannerHolder.setVisibility(visible ? View.VISIBLE : View.GONE);
        // try again for a rewarded ad whenever the player is between runs
        if (visible) loadRewarded();
    }

    @Override
    public boolean isRewardedReady() {
        return rewardedAd != null;
    }

    @Override
    public void showRewarded() {
        RewardedAd ad = rewardedAd;
        if (ad == null) {
            gameView.onRewardResult(false);
            return;
        }
        rewardedAd = null; // each rewarded ad can be shown only once
        final boolean[] earned = {false};
        ad.setFullScreenContentCallback(new FullScreenContentCallback() {
            @Override
            public void onAdDismissedFullScreenContent() {
                gameView.onRewardResult(earned[0]);
                goImmersive();
                loadRewarded();
            }

            @Override
            public void onAdFailedToShowFullScreenContent(AdError error) {
                gameView.onRewardResult(false);
                loadRewarded();
            }
        });
        ad.show(this, reward -> earned[0] = true);
    }

    // ---------------------------------------------------------------- lifecycle

    private void handleBack() {
        if (!gameView.onBack()) finish();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // Android 12 and older; newer versions use the callback above.
        handleBack();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) goImmersive();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (bannerView != null) bannerView.resume();
        gameView.resume();
    }

    @Override
    protected void onPause() {
        gameView.pause();
        if (bannerView != null) bannerView.pause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (bannerView != null) bannerView.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void goImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN);
        }
    }
}
