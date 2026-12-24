package com.tarjamah.video.browser

/**
 * Injects a lightweight caption observer into any web page loaded in the built-in browser.
 * Supports YouTube captions, standard HTML5 <video> textTracks, Video.js, Vimeo, TED, Coursera,
 * and common subtitle DOM containers, forwarding unique English lines to the native bridge.
 */
object CaptionExtractorJs {

    val SCRIPT: String = """
        (function() {
            if (window.__tarjamahCaptionHooked) return;
            window.__tarjamahCaptionHooked = true;

            var lastSent = '';
            var lastSentAt = 0;

            function sendCaption(raw) {
                if (!raw || !window.TarjamahBridge) return;
                var text = raw.replace(/\s+/g, ' ').trim();
                if (text.length < 2 || text.length > 350) return;
                var now = Date.now();
                if (text === lastSent && (now - lastSentAt) < 4000) return;
                lastSent = text;
                lastSentAt = now;
                try {
                    window.TarjamahBridge.onCaption(text);
                } catch (e) {}
            }

            // 1. Hook HTML5 <video> textTracks across all sites
            function hookVideoTracks(video) {
                if (!video || video.__tarjamahTracked) return;
                video.__tarjamahTracked = true;
                try {
                    var tracks = video.textTracks;
                    if (!tracks) return;
                    for (var i = 0; i < tracks.length; i++) {
                        (function(track) {
                            if (track.kind === 'subtitles' || track.kind === 'captions') {
                                // Activate English track automatically if none is showing
                                var lang = (track.language || '').toLowerCase();
                                if (track.mode === 'disabled' && (lang.startsWith('en') || lang === '')) {
                                    track.mode = 'hidden';
                                }
                                track.addEventListener('cuechange', function() {
                                    if (!track.activeCues || track.activeCues.length === 0) return;
                                    var lines = [];
                                    for (var j = 0; j < track.activeCues.length; j++) {
                                        var cueText = track.activeCues[j].text || '';
                                        cueText = cueText.replace(/<[^>]+>/g, '');
                                        if (cueText.trim()) lines.push(cueText.trim());
                                    }
                                    if (lines.length) sendCaption(lines.join(' '));
                                });
                            }
                        })(tracks[i]);
                    }
                } catch (e) {}
            }

            // 2. Poll common subtitle DOM selectors (YouTube, Vimeo, Coursera, Video.js, TED, etc.)
            var SELECTORS = [
                '.ytp-caption-segment',
                '.ytm-caption-window',
                '.caption-visual-line',
                '.vjs-text-track-display',
                '.vp-captions',
                '.jw-text-track-cue',
                '.plyr__captions',
                '.shaka-text-container',
                '[class*="caption-text"]',
                '[class*="subtitle-text"]',
                '[data-purpose="captions-cue-text"]'
            ];

            function scanDom() {
                // Re-hook dynamically injected videos
                var videos = document.querySelectorAll('video');
                for (var v = 0; v < videos.length; v++) {
                    hookVideoTracks(videos[v]);
                }

                // Check visible caption containers
                for (var s = 0; s < SELECTORS.length; s++) {
                    var els = document.querySelectorAll(SELECTORS[s]);
                    if (els && els.length > 0) {
                        var parts = [];
                        for (var k = 0; k < els.length; k++) {
                            var t = (els[k].innerText || els[k].textContent || '').trim();
                            if (t) parts.push(t);
                        }
                        if (parts.length > 0) {
                            sendCaption(parts.join(' '));
                            break;
                        }
                    }
                }
            }

            // Observe mutations fast + periodic safety poll
            var observer = new MutationObserver(function() {
                scanDom();
            });
            if (document.body) {
                observer.observe(document.body, { childList: true, subtree: true, characterData: true });
            }
            setInterval(scanDom, 450);
            scanDom();
        })();
    """.trimIndent()
}
