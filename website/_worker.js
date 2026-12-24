// Cloudflare Pages runs this before serving website/. It sends the other hosts that
// serve the site to kyllene.app, so search engines see one address. Deploy previews
// (<hash>.kyllene.pages.dev) are left alone.
const CANONICAL = "kyllene.app";
const REDIRECTED = new Set(["www.kyllene.app", "kyllene.pages.dev"]);
// A software centre opens these by type: the Flatpak install file and the repository file.
const FLATPAK_TYPES = {
  ".flatpakref": "application/vnd.flatpak.ref",
  ".flatpakrepo": "application/vnd.flatpak.repo",
};

const RELEASES = "https://github.com/Giton22/kyllene/releases";
const LATEST = `${RELEASES}/latest`;
// /download/<name> goes to that file in the newest release. The names are the ones release.yml gives them.
const DOWNLOADS = {
  android: (v) => `kyllene-${v}_arm64-v8a.apk`,
  windows: (v) => `kyllene-desktop-${v}.msi`,
  macos: (v) => `kyllene-desktop-${v}.dmg`,
  debian: (v) => `kyllene-desktop-${v}_amd64.deb`,
  wear: (v) => `kyllene-wear-${v}.apk`,
  pebble: (v) => `kyllene-pebble-${v}.pbw`,
};

// The newest release's file, or its page when the file can't be found there. The tag is read from where GitHub
// sends /releases/latest, since its API allows few calls from an address many workers share.
async function downloadUrl(fileName) {
  try {
    // One limit for both calls, so a slow GitHub still ends at the release page.
    const options = { method: "HEAD", redirect: "manual", signal: AbortSignal.timeout(4000) };
    const latest = await fetch(LATEST, options);
    const tag = latest.headers.get("Location")?.match(/\/releases\/tag\/(v[\w.-]+)$/)?.[1];
    if (!tag) return LATEST;
    const file = `${RELEASES}/download/${tag}/${fileName(tag.slice(1))}`;
    const found = await fetch(file, options);
    return found.status < 400 ? file : LATEST;
  } catch {
    return LATEST;
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (REDIRECTED.has(url.hostname)) {
      url.hostname = CANONICAL;
      url.protocol = "https:";
      return Response.redirect(url.toString(), 301);
    }
    const name = url.pathname.match(/^\/download\/([a-z]+)\/?$/)?.[1];
    if (name && Object.hasOwn(DOWNLOADS, name)) {
      const location = await downloadUrl(DOWNLOADS[name]);
      return new Response(null, {
        status: 302,
        headers: {
          Location: location,
          // The release page is a fallback, so the next click tries for the file again.
          "Cache-Control": location === LATEST ? "no-store" : "public, max-age=300",
          "X-Robots-Tag": "noindex",
        },
      });
    }
    const response = await env.ASSETS.fetch(request);
    const type = Object.entries(FLATPAK_TYPES).find(([end]) => url.pathname.endsWith(end))?.[1];
    if (!type || !response.ok) return response;
    const typed = new Response(response.body, response);
    typed.headers.set("Content-Type", type);
    return typed;
  },
};
