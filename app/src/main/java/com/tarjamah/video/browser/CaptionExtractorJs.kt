package com.tarjamah.video.browser

/**
 * Injects a lightweight, throttled caption observer into any web page loaded in the built-in browser.
 * Avoids synchronous DOM reflows and MutationObserver storms so video playback stays smooth.
 */
object CaptionExtractorJs {

    val SCRIPT: String = """
        (function() {
            if (window.__tarjamahCaptionHooked) {
                if (typeof window.__tarjamahScan === 'function') window.__tarjamahScan();
                return;
            }
            window.__tarjamahCaptionHooked = true;

            var lastSent = '';
            var lastSentAt = 0;
            var lastUrl = location.href;
            var debounceTimer = null;
            var sendTimer = null;
            var pendingText = '';

            // Strict, high-precision subtitle selectors (no expensive wildcard scans)
            var SELECTORS = [
                '.ytp-caption-segment',
                '.ytm-caption-window',
                '.caption-visual-line',
                '.vjs-text-track-display',
                '.vp-captions',
                '.jw-text-track-cue',
                '.plyr__captions',
                '.shaka-text-container',
                '[data-purpose="captions-cue-text"]'
            ];

            // Detect lines that are mostly Arabic already or pure noise
            var ARABIC_RE = /[\u0600-\u06FF]/;
            var LATIN_RE = /[A-Za-z]/;
            var NOISE_RE = /(\[.*?\]|\((?:music|applause|laughter|sighs?|cheering|inaudible|crosstalk|coughing)\)|♪+|♫+)/gi;

            function cleanCaption(raw) {
                if (!raw) return '';
                var text = raw.replace(/<[^>]+>/g, ' ')
                    .replace(NOISE_RE, ' ')
                    .replace(/\s+/g, ' ')
                    .trim();
                if (text.length < 3 || text.length > 320) return '';
                // Skip if no Latin letters or already mostly Arabic
                if (!LATIN_RE.test(text)) return '';
                var arCount = (text.match(/[\u0600-\u06FF]/g) || []).length;
                if (arCount > text.length * 0.35) return '';
                return text;
            }

            function emitNow(text) {
                if (!window.TarjamahBridge || !text) return;
                var now = Date.now();
                if (text === lastSent && (now - lastSentAt) < 4000) return;
                lastSent = text;
                lastSentAt = now;
                try {
                    window.TarjamahBridge.onCaption(text);
                } catch (e) {}
            }

            function queueCaption(raw) {
                var text = cleanCaption(raw);
                if (!text) return;
                if (text === lastSent) return;

                // If auto-captions just appended words quickly, wait a brief moment so we send a fuller phrase
                var isGrowing = lastSent && text.indexOf(lastSent) === 0 && (Date.now() - lastSentAt) < 900;
                pendingText = text;
                if (sendTimer) {
                    clearTimeout(sendTimer);
                    sendTimer = null;
                }
                if (isGrowing) {
                    sendTimer = setTimeout(function() {
                        emitNow(pendingText);
                    }, 220);
                } else {
                    emitNow(text);
                }
            }

            function resetIfNavigated() {
                if (location.href !== lastUrl) {
                    lastUrl = location.href;
                    lastSent = '';
                    lastSentAt = 0;
                    pendingText = '';
                    if (sendTimer) {
                        clearTimeout(sendTimer);
                        sendTimer = null;
                    }
                }
            }

            // 1. Hook HTML5 <video> textTracks — strictly prefer English tracks
            function hookVideoTracks(video) {
                if (!video || video.__tarjamahTracked) return;
                video.__tarjamahTracked = true;
                try {
                    var tracks = video.textTracks;
                    if (!tracks || tracks.length === 0) return;

                    var englishTrack = null;
                    for (var i = 0; i < tracks.length; i++) {
                        var t = tracks[i];
                        if (t.kind !== 'subtitles' && t.kind !== 'captions') continue;
                        var lang = (t.language || '').toLowerCase();
                        if (lang.indexOf('en') === 0) {
                            englishTrack = t;
                            break;
                        }
                    }

                    // If no explicit English track, only fall back to an unlabeled track
                    var targetTrack = englishTrack;
                    if (!targetTrack) {
                        for (var k = 0; k < tracks.length; k++) {
                            var tk = tracks[k];
                            if ((tk.kind === 'subtitles' || tk.kind === 'captions') && !(tk.language || '').trim()) {
                                targetTrack = tk;
                                break;
                            }
                        }
                    }
                    if (!targetTrack) return;

                    if (targetTrack.mode === 'disabled') {
                        targetTrack.mode = 'hidden';
                    }
                    targetTrack.addEventListener('cuechange', function() {
                        if (!targetTrack.activeCues || targetTrack.activeCues.length === 0) return;
                        var lines = [];
                        for (var j = 0; j < targetTrack.activeCues.length; j++) {
                            var cueText = (targetTrack.activeCues[j].text || '').trim();
                            if (cueText && lines.indexOf(cueText) === -1) lines.push(cueText);
                        }
                        if (lines.length) queueCaption(lines.join(' '));
                    });
                } catch (e) {}
            }

            function scanDom() {
                resetIfNavigated();

                var videos = document.getElementsByTagName('video');
                for (var v = 0; v < videos.length; v++) {
                    hookVideoTracks(videos[v]);
                }

                // Use textContent (no layout reflow!) instead of innerText
                for (var s = 0; s < SELECTORS.length; s++) {
                    var els = document.querySelectorAll(SELECTORS[s]);
                    if (!els || els.length === 0) continue;
                    var parts = [];
                    var seen = {};
                    for (var k = 0; k < els.length; k++) {
                        var el = els[k];
                        // Skip detached/empty nodes cheaply
                        var t = (el.textContent || '').replace(/\s+/g, ' ').trim();
                        if (t && !seen[t]) {
                            seen[t] = true;
                            parts.push(t);
                        }
                    }
                    if (parts.length > 0) {
                        queueCaption(parts.join(' '));
                        break;
                    }
                }
            }

            function scheduleScan() {
                if (debounceTimer) return;
                debounceTimer = setTimeout(function() {
                    debounceTimer = null;
                    scanDom();
                }, 260);
            }

            window.__tarjamahReset = function() {
                lastSent = '';
                lastSentAt = 0;
                pendingText = '';
                lastUrl = location.href;
                if (sendTimer) {
                    clearTimeout(sendTimer);
                    sendTimer = null;
                }
                scheduleScan();
            };
            window.__tarjamahScan = scheduleScan;

            // Observe mutations with debounce so rapid video DOM updates never choke WebView
            var observer = new MutationObserver(scheduleScan);
            function attachObserver() {
                if (document.body) {
                    observer.observe(document.body, { childList: true, subtree: true });
                }
            }
            attachObserver();
            // Gentle fallback poll for textTracks / SPA navigation
            setInterval(scanDom, 800);
            scanDom();
        })();
    """.trimIndent()
}
