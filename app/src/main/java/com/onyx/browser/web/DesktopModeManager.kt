package com.onyx.browser.web

import android.content.Context
import android.os.Build
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * Manages Desktop Mode viewport scaling, zoom-out auto-fitting, and Client Hints spoofing.
 *
 * Replicates Brave/Chrome Android desktop mode behavior where the layout viewport is pinned to
 * the industry-standard 980 CSS pixels and the initial page scale is computed to fit the device
 * display width (~40% on standard mobile displays), allowing full desktop layout visibility
 * and smooth pinch-to-zoom.
 *
 * In addition to DOM-level viewport and navigator.userAgentData polyfills, it applies
 * network-level User-Agent Client Hints via [WebSettingsCompat.setUserAgentMetadata] to guarantee
 * that Sec-CH-UA-Mobile (?0 for desktop, ?1 for mobile) and Sec-CH-UA-Platform headers are
 * correctly communicated to servers on initial HTTP/HTTPS requests.
 */
object DesktopModeManager {

    /** Standard desktop layout viewport width in CSS pixels (Chromium / WebKit default) */
    const val DEFAULT_DESKTOP_WIDTH = 980

    /**
     * Calculates the initial zoom percentage for WebView.setInitialScale() so that a
     * [targetWidth] CSS-pixel desktop viewport fits cleanly across the device display width.
     *
     * In Chromium Android WebView (`aw_settings.cc`), `setInitialScale(percent)` maps to:
     *   `page_scale_factor = percent / (dip_scale * 100.0f)`
     *
     * To achieve `page_scale_factor = min(1.0, screenWidthDp / targetWidth)`:
     *   `percent = min(density * 100, (widthPixels / targetWidth) * 100)`
     *
     * Example (1080px phone, density = 3.0 -> 360dp):
     *   percent = (1080 / 980) * 100 = 110 -> page_scale_factor = 110 / 300 = 0.367 (980px fits 360dp).
     * Example (2560px tablet, density = 2.0 -> 1280dp):
     *   percent = min(200, 261) = 200 -> page_scale_factor = 200 / 200 = 1.0 (no upscaling).
     */
    fun calculateDesktopScalePercent(context: Context, targetWidth: Int = DEFAULT_DESKTOP_WIDTH): Int {
        val displayMetrics = context.resources.displayMetrics
        val density = displayMetrics.density.coerceAtLeast(1f)
        val maxScalePercent = (density * 100f).toInt().coerceAtLeast(100)
        val fitWidthPercent = ((displayMetrics.widthPixels / targetWidth.toFloat()) * 100f).toInt()
        return fitWidthPercent.coerceIn(25, maxScalePercent)
    }

    @Volatile
    private var defaultUserAgentMetadata: UserAgentMetadata? = null

    /**
     * Applies network-level User-Agent Client Hints (Sec-CH-UA, Sec-CH-UA-Mobile, Sec-CH-UA-Platform)
     * via [WebSettingsCompat.setUserAgentMetadata] to guarantee that initial HTTP requests accurately
     * communicate desktop vs mobile mode before any HTML/JS is delivered.
     *
     * In addition to toggling Sec-CH-UA-Mobile to ?0 (desktop) or ?1 (mobile), it sanitizes
     * any "Android WebView" leak from the Sec-CH-UA brand list, ensuring compatibility with
     * strict anti-bot systems and Google Sign-In.
     */
    fun applyClientHintsMetadata(
        settings: WebSettings,
        isDesktopMode: Boolean,
        spoofTemplateKey: String = UserAgentManager.KEY_DEFAULT,
        context: Context? = null
    ) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return

        try {
            if (defaultUserAgentMetadata == null && !isDesktopMode) {
                try {
                    defaultUserAgentMetadata = WebSettingsCompat.getUserAgentMetadata(settings)
                } catch (_: Throwable) {
                    null
                }
            }

            val defaultMetadata = defaultUserAgentMetadata
            val sourceMetadata = defaultMetadata ?: try {
                WebSettingsCompat.getUserAgentMetadata(settings)
            } catch (_: Throwable) {
                null
            }

            val metadata = if (isDesktopMode) {
                val desktopBrands = sanitizeBrands(sourceMetadata?.brandVersionList, context)

                val (platform, arch, bitness) = when (spoofTemplateKey) {
                    UserAgentManager.KEY_MACOS_SAFARI, UserAgentManager.KEY_MACOS_CHROME ->
                        Triple("macOS", "arm", 64)
                    UserAgentManager.KEY_LINUX_FIREFOX ->
                        Triple("Linux", "x86", 64)
                    UserAgentManager.KEY_CHROME_OS ->
                        Triple("Chrome OS", "x86", 64)
                    else -> // Windows Chrome / Edge / default desktop
                        Triple("Windows", "x86", 64)
                }

                val builder = if (sourceMetadata != null) {
                    UserAgentMetadata.Builder(sourceMetadata)
                } else {
                    UserAgentMetadata.Builder()
                }

                builder.setBrandVersionList(desktopBrands)
                    .setMobile(false)
                    .setPlatform(platform)
                    .setPlatformVersion(if (platform == "Windows") "15.0.0" else "")
                    .setArchitecture(arch)
                    .setBitness(bitness)
                    .setModel("")
                    .build()
            } else {
                val mobileBrands = sanitizeBrands(defaultMetadata?.brandVersionList ?: sourceMetadata?.brandVersionList, context)
                val builder = if (defaultMetadata != null) {
                    UserAgentMetadata.Builder(defaultMetadata)
                } else if (sourceMetadata != null) {
                    UserAgentMetadata.Builder(sourceMetadata)
                } else {
                    UserAgentMetadata.Builder()
                }

                val arch = if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) "arm64" else "arm"
                val bitness = if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) 64 else 32

                builder.setBrandVersionList(mobileBrands)
                    .setMobile(true)
                    .setPlatform("Android")
                    .setPlatformVersion(Build.VERSION.RELEASE)
                    .setArchitecture(arch)
                    .setBitness(bitness)
                    .setModel(Build.MODEL)
                    .build()
            }

            WebSettingsCompat.setUserAgentMetadata(settings, metadata)
        } catch (e: Throwable) {
            android.util.Log.e("DesktopModeManager", "Failed to apply UserAgentMetadata client hints", e)
        }
    }

    private fun sanitizeBrands(
        brandList: List<UserAgentMetadata.BrandVersion>?,
        context: Context?
    ): List<UserAgentMetadata.BrandVersion> {
        val list = brandList ?: emptyList()
        val mapped = list.map { bv ->
            val brand = if (bv.brand.contains("Android", ignoreCase = true) ||
                bv.brand.contains("WebView", ignoreCase = true)
            ) {
                "Google Chrome"
            } else {
                bv.brand
            }
            UserAgentMetadata.BrandVersion.Builder()
                .setBrand(brand)
                .setMajorVersion(bv.majorVersion)
                .setFullVersion(bv.fullVersion)
                .build()
        }

        if (mapped.isNotEmpty()) return mapped

        val ver = UserAgentManager.getSystemChromiumVersion(context)
        val major = ver.substringBefore(".")
        return listOf(
            UserAgentMetadata.BrandVersion.Builder().setBrand("Chromium").setMajorVersion(major).setFullVersion(ver).build(),
            UserAgentMetadata.BrandVersion.Builder().setBrand("Google Chrome").setMajorVersion(major).setFullVersion(ver).build(),
            UserAgentMetadata.BrandVersion.Builder().setBrand("Not=A?Brand").setMajorVersion("24").setFullVersion("24.0.0.0").build()
        )
    }

    /**
     * Document-Start script injected into every page via [androidx.webkit.WebViewCompat.addDocumentStartJavaScript].
     *
     * Intercepts mobile `<meta name="viewport">` elements as the HTML parser attaches them to the DOM,
     * rewriting them to desktop width (980px) before layout calculation occurs.
     * Also spoofs `navigator.userAgentData` (Client Hints) and `navigator.platform` for desktop parity.
     */
    val DESKTOP_VIEWPORT_SCRIPT: String
        get() {
            val ver = UserAgentManager.getSystemChromiumVersion(null)
            val major = ver.substringBefore(".")
            return """
        (function() {
            var host = (location.hostname || '').toLowerCase();
            var href = (location.href || '').toLowerCase();
            var ref = (document.referrer || '').toLowerCase();
            var path = (location.pathname || '').toLowerCase();
            if (/fbsbx\.com|accountkit\.com|arkose|funcaptcha|matchkey|turnstile|recaptcha|hcaptcha|datadome|perimeterx|kasada|geetest|challenges\.cloudflare\.com/i.test(host + ' ' + href + ' ' + ref) ||
                (host.indexOf('facebook.com') !== -1 && (path.indexOf('/checkpoint/') !== -1 || href.indexOf('checkpoint') !== -1)) ||
                path.indexOf('/captcha/') !== -1 || path.indexOf('/challenge/') !== -1 || path.indexOf('/fc/') !== -1 ||
                href.indexOf('/checkpoint/') !== -1 || href.indexOf('/challenge/') !== -1 || href.indexOf('/captcha/') !== -1) {
                return;
            }

            function isDesktopModeActive() {
                try {
                    if (window.OnyxShieldBridge && typeof window.OnyxShieldBridge.isDesktopModeActive === 'function') {
                        return !!window.OnyxShieldBridge.isDesktopModeActive(window.location.href);
                    }
                } catch (e) {}
                try {
                    var ua = navigator.userAgent || '';
                    return !/Android|Mobile|iPhone|iPad/i.test(ua) && /(Windows NT|Macintosh|X11|CrOS)/i.test(ua);
                } catch (e) {}
                return false;
            }

            function initDesktopMode() {
                if (window.__onyxDesktopModeInjected) return;
                window.__onyxDesktopModeInjected = true;

                var uaStr = navigator.userAgent || '';
                var majorMatch = uaStr.match(/Chrome\/([0-9]+)/);
                var fullMatch = uaStr.match(/Chrome\/([0-9.]+)/);
                var chromeMajor = majorMatch ? majorMatch[1] : '$major';
                var chromeFull = fullMatch ? fullMatch[1] : '$ver';

                var spoofPlatform = 'Windows';
                var spoofNavPlatform = 'Win32';
                var spoofArch = 'x86';
                var spoofPlatformVersion = '15.0.0';
                if (/Macintosh|Mac OS X/i.test(uaStr)) {
                    spoofPlatform = 'macOS';
                    spoofNavPlatform = 'MacIntel';
                    spoofArch = 'arm';
                    spoofPlatformVersion = '';
                } else if (/CrOS/i.test(uaStr)) {
                    spoofPlatform = 'Chrome OS';
                    spoofNavPlatform = 'Linux x86_64';
                    spoofPlatformVersion = '';
                } else if (/Linux/i.test(uaStr) && !/Android/i.test(uaStr)) {
                    spoofPlatform = 'Linux';
                    spoofNavPlatform = 'Linux x86_64';
                    spoofPlatformVersion = '';
                }

                // ── 1. Spoof Client Hints (navigator.userAgentData & Navigator.prototype) ──
                try {
                    var desktopBrands = [
                        { brand: 'Chromium', version: chromeMajor },
                        { brand: 'Google Chrome', version: chromeMajor },
                        { brand: 'Not=A?Brand', version: '24' }
                    ];
                    var desktopUaData = {
                        mobile: false,
                        platform: spoofPlatform,
                        brands: desktopBrands,
                        getHighEntropyValues: function(hints) {
                            return Promise.resolve({
                                mobile: false,
                                platform: spoofPlatform,
                                platformVersion: spoofPlatformVersion,
                                architecture: spoofArch,
                                bitness: '64',
                                model: '',
                                uaFullVersion: chromeFull,
                                brands: desktopBrands,
                                fullVersionList: desktopBrands
                            });
                        },
                        toJSON: function() {
                            return { mobile: false, platform: spoofPlatform, brands: desktopBrands };
                        }
                    };
                    Object.defineProperty(navigator, 'userAgentData', {
                        get: function() { return desktopUaData; },
                        configurable: true,
                        enumerable: true
                    });
                    if (window.Navigator && window.Navigator.prototype) {
                        try {
                            Object.defineProperty(window.Navigator.prototype, 'userAgentData', {
                                get: function() { return desktopUaData; },
                                configurable: true,
                                enumerable: true
                            });
                        } catch (_) {}
                    }
                } catch (e) {}

                // ── 2. Spoof navigator.platform ─────────────────────────────────────────────
                try {
                    Object.defineProperty(navigator, 'platform', {
                        get: function() { return spoofNavPlatform; },
                        configurable: true,
                        enumerable: true
                    });
                } catch (e) {}

                // ── 3. Desktop Viewport Scaling & Zoom-out Enforcement ─────────────────────
                var TARGET_DESKTOP_WIDTH = $DEFAULT_DESKTOP_WIDTH;

                function computeDesktopViewportContent() {
                    var screenW = (window.screen && window.screen.width) ? window.screen.width : 390;
                    if (window.innerWidth && window.innerHeight && window.innerWidth > window.innerHeight && screenW < window.screen.height) {
                        screenW = window.screen.height;
                    }
                    var scale = Math.min(1.0, screenW / TARGET_DESKTOP_WIDTH);
                    scale = Math.round(scale * 1000) / 1000;
                    return 'width=' + TARGET_DESKTOP_WIDTH + ', initial-scale=' + scale + ', minimum-scale=0.25, maximum-scale=5.0, user-scalable=yes';
                }

                function enforceMetaViewport(metaNode) {
                    if (!metaNode) return;
                    try {
                        var desiredContent = computeDesktopViewportContent();
                        if (metaNode.getAttribute('content') !== desiredContent) {
                            metaNode.setAttribute('content', desiredContent);
                        }
                    } catch (e) {}
                }

                try {
                    var observer = new MutationObserver(function(mutations) {
                        for (var i = 0; i < mutations.length; i++) {
                            var mut = mutations[i];
                            if (mut.type === 'childList') {
                                for (var j = 0; j < mut.addedNodes.length; j++) {
                                    var node = mut.addedNodes[j];
                                    if (node.nodeType === 1 && node.nodeName === 'META') {
                                        var name = (node.getAttribute('name') || '').toLowerCase();
                                        if (name === 'viewport') {
                                            enforceMetaViewport(node);
                                        }
                                    }
                                }
                            } else if (mut.type === 'attributes' && mut.target && mut.target.nodeName === 'META') {
                                var attrName = (mut.target.getAttribute('name') || '').toLowerCase();
                                if (attrName === 'viewport') {
                                    enforceMetaViewport(mut.target);
                                }
                            }
                        }
                    });

                    var target = document.documentElement || document;
                    observer.observe(target, { childList: true, subtree: true, attributes: true, attributeFilter: ['content'] });
                } catch (e) {}

                function ensureMetaViewport() {
                    try {
                        var meta = document.querySelector('meta[name="viewport"]');
                        if (!meta) {
                            meta = document.createElement('meta');
                            meta.name = 'viewport';
                            enforceMetaViewport(meta);
                            var head = document.head || document.getElementsByTagName('head')[0] || document.documentElement;
                            if (head) {
                                head.appendChild(meta);
                            }
                        } else {
                            enforceMetaViewport(meta);
                        }
                    } catch (e) {}
                }

                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', ensureMetaViewport);
                } else {
                    ensureMetaViewport();
                }

                window.addEventListener('orientationchange', function() {
                    setTimeout(ensureMetaViewport, 150);
                }, { passive: true });
            }

            if (isDesktopModeActive()) {
                initDesktopMode();
            } else if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', function() {
                    if (isDesktopModeActive()) {
                        initDesktopMode();
                    }
                }, { once: true });
            }
        })();
            """.trimIndent()
        }

    /**
     * Executes post-load reinforcement to guarantee desktop viewport attributes and overview
     * scaling on pages loaded dynamically or via Single Page App routing.
     */
    fun enforceDesktopViewport(view: WebView?) {
        val js = """
            (function() {
                try {
                    var TARGET_DESKTOP_WIDTH = $DEFAULT_DESKTOP_WIDTH;
                    var screenW = (window.screen && window.screen.width) ? window.screen.width : 390;
                    if (window.innerWidth && window.innerHeight && window.innerWidth > window.innerHeight && screenW < window.screen.height) {
                        screenW = window.screen.height;
                    }
                    var scale = Math.min(1.0, screenW / TARGET_DESKTOP_WIDTH);
                    scale = Math.round(scale * 1000) / 1000;
                    var desiredContent = 'width=' + TARGET_DESKTOP_WIDTH + ', initial-scale=' + scale + ', minimum-scale=0.25, maximum-scale=5.0, user-scalable=yes';

                    var meta = document.querySelector('meta[name="viewport"]');
                    if (!meta) {
                        meta = document.createElement('meta');
                        meta.name = 'viewport';
                        meta.setAttribute('content', desiredContent);
                        var head = document.head || document.getElementsByTagName('head')[0] || document.documentElement;
                        if (head) head.appendChild(meta);
                    } else if (meta.getAttribute('content') !== desiredContent) {
                        meta.setAttribute('content', desiredContent);
                    }
                } catch (e) {}
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }
}
