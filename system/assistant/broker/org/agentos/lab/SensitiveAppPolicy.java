package org.agentos.lab;

import java.util.List;
import java.util.Set;

/**
 * Curated default package policy for financial, payment, banking, wallet, password-manager, and
 * authenticator applications that must not be automated or silently captured without explicit
 * user configuration. Messaging apps remain excluded so foreground draft handoff and user-approved
 * dining flows keep working.
 */
public final class SensitiveAppPolicy {
    private static final List<String> DEFAULT_SENSITIVE_PACKAGES = List.of(
            // Payments / Fintech
            "com.eg.android.AlipayGphone",
            "com.paypal.android.p2pmobile",
            "com.revolut.revolut",
            "com.mercury.bank",
            "com.transferwise.android",
            "com.venmo",
            "com.squareup.cash",
            "com.google.android.apps.walletnfcrel",
            "com.unionpay",
            "com.stripe.android.dashboard",
            // Major Banks
            "com.icbc",
            "com.chinamworld.main",
            "com.chinamworld.bocmbci",
            "com.android.bankabc",
            "cmb.pb",
            "com.chase.sig.android",
            "com.infonow.bofa",
            "com.wf.wellsfargomobile",
            "com.citi.citimobile",
            "com.monzo.android",
            "uk.co.hsbc.hsbcukmobilebanking",
            // Crypto Wallets / Exchanges
            "com.coinbase.android",
            "com.binance.dev",
            "io.metamask",
            "com.wallet.crypto.trustapp",
            // Password Managers & 2FA Authenticators
            "com.google.android.apps.authenticator2",
            "com.azure.authenticator",
            "com.authy.authy",
            "com.onepassword.android",
            "com.agilebits.onepassword",
            "com.x8bit.bitwarden",
            "com.dashlane",
            "keepass2android.keepass2android",
            // System Keychain
            "com.android.keychain");

    private static final Set<String> SENSITIVE_SET = Set.copyOf(DEFAULT_SENSITIVE_PACKAGES);

    private SensitiveAppPolicy() {}

    /** Returns the unmodifiable default list of blocked sensitive package names. */
    public static List<String> defaultBlockedPackages() {
        return DEFAULT_SENSITIVE_PACKAGES;
    }

    /** Extracts a valid Android package name from a foreground component/activity label. */
    public static String packageFromForeground(String foreground) {
        if (foreground == null) return "";
        int slash = foreground.indexOf('/');
        String candidate = (slash >= 0 ? foreground.substring(0, slash) : foreground).trim();
        return candidate.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+") ? candidate : "";
    }

    /** Returns true when {@code packageName} belongs to the built-in sensitive package set. */
    public static boolean isSensitivePackage(String packageName) {
        return packageName != null && SENSITIVE_SET.contains(packageName);
    }

    /** Returns true when {@code foreground} identifies a built-in sensitive package. */
    public static boolean isSensitiveForeground(String foreground) {
        return isSensitivePackage(packageFromForeground(foreground));
    }
}
