// Offline shell for the dashboard. Everything it touches is this site's own files.
// The page, its stylesheet and its script go to the network first, so a new build
// shows up on the next load; the cached copy is the offline fallback. Fonts and
// icons are served from the cache and refreshed in the background.
// Bump CACHE whenever the build changes.
const CACHE = 'amino-dbb93a7d2e';
const ASSETS = [
    './',
    './index.html',
    './app.js?v=dbb93a7d2e',
    './style.css?v=dbb93a7d2e',
    './manifest.webmanifest',
    './fonts/inter-latin.woff2',
    './fonts/sourceserif4-latin.woff2',
    './icons/icon-192.png',
    './icons/icon-512.png',
    './icons/maskable-512.png',
    './icons/apple-touch-icon.png',
];

self.addEventListener('install', (event) => {
    event.waitUntil(
        caches
            .open(CACHE)
            .then((cache) => cache.addAll(ASSETS))
            .then(() => self.skipWaiting()),
    );
});

self.addEventListener('activate', (event) => {
    event.waitUntil(
        caches
            .keys()
            .then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
            .then(() => self.clients.claim()),
    );
});

self.addEventListener('fetch', (event) => {
    const request = event.request;
    if (request.method !== 'GET') return;
    const url = new URL(request.url);
    if (url.origin !== self.location.origin) return;

    const fresh = request.mode === 'navigate' || request.destination === 'style' || request.destination === 'script';

    if (fresh) {
        // Navigations bypass the HTTP cache: the page has to be the current build,
        // otherwise the stamped asset URLs inside it point at the old files.
        const network = request.mode === 'navigate' ? fetch(request, { cache: 'no-store' }) : fetch(request);
        event.respondWith(
            network
                .then((response) => {
                    const copy = response.clone();
                    caches.open(CACHE).then((cache) => cache.put(request, copy));
                    return response;
                })
                .catch(() => caches.match(request, { ignoreSearch: true }).then((hit) => hit || caches.match('./index.html'))),
        );
        return;
    }

    event.respondWith(
        caches.match(request, { ignoreSearch: true }).then((hit) => {
            const network = fetch(request)
                .then((response) => {
                    const copy = response.clone();
                    caches.open(CACHE).then((cache) => cache.put(request, copy));
                    return response;
                })
                .catch(() => hit);
            return hit || network;
        }),
    );
});
