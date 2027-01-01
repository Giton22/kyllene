// Every page works without this file: the links in the markup are the fallback.

// The page's own words that a script changes are in its markup (data-second-action, data-stars), in its language.
const pageLanguage = document.documentElement.lang;

// On the English page, offer the visitor's own language. Only a link: a redirect would hide pages from search engines.
const hint = document.querySelector("[data-lang-hint]");
if (hint) {
  const offers = {
    de: ["/de/", "Diese Seite auf Deutsch lesen"],
    es: ["/es/", "Leer esta página en español"],
    fr: ["/fr/", "Lire cette page en français"],
    hu: ["/hu/", "Az oldal magyarul"],
    pt: ["/pt-br/", "Ler esta página em português", "pt-BR"],
    zh: ["/zh-cn/", "阅读简体中文版", "zh-CN"],
  };
  const language = navigator.language.slice(0, 2).toLowerCase();
  if (Object.hasOwn(offers, language)) {
    const [href, text, tag = language] = offers[language];
    const link = document.createElement("a");
    link.href = href;
    link.lang = link.hreflang = tag;
    link.textContent = text;
    hint.append(link);
    hint.hidden = false;
  }
}

// The phone menu closes on a link in it, a tap outside it, or Escape.
document.querySelectorAll(".menu").forEach((menu) => {
  document.addEventListener("click", (event) => {
    if (!menu.contains(event.target) || event.target.closest("nav a")) menu.open = false;
  });
  menu.addEventListener("keydown", (event) => {
    if (event.key !== "Escape" || !menu.open) return;
    menu.open = false;
    menu.querySelector("summary").focus();
  });
});

const install = document.querySelector("#install");
if (install) {
  const agent = navigator.userAgent;
  const system =
    /Android/.test(agent) ? "android"
    // An iPad calls itself a Mac, but only the iPad has a touch screen.
    : /iPhone|iPad/.test(agent) || (/Macintosh/.test(agent) && navigator.maxTouchPoints > 1) ? "ios"
    : /Windows/.test(agent) ? "windows"
    : /Macintosh/.test(agent) ? "macos"
    : /Linux/.test(agent) ? "linux"
    : "other";

  document.querySelectorAll("[data-get-android]").forEach((link) => {
    if (system === "android") {
      // The download starts and the page stays, so show what to do with the file.
      link.addEventListener("click", () => { setTimeout(() => install.scrollIntoView(), 400); });
    } else {
      // An APK is no use on this device: the install section has the code to scan with the phone.
      link.href = "#install";
    }
  });

  const desktop = { windows: "Windows", macos: "Mac", linux: "Linux" }[system];
  const second = document.querySelector("[data-second-action]");
  if (desktop && second) {
    second.href = "/desktop/";
    second.textContent = second.dataset.secondAction.replace("{system}", desktop);
  }
}

// The screenshots are a row to swipe on narrow screens; there, and only there, the arrow keys need to reach it.
const shots = document.querySelector(".shots");
if (shots) {
  new ResizeObserver(() => {
    if (shots.scrollWidth > shots.clientWidth) shots.tabIndex = 0;
    else shots.removeAttribute("tabindex");
  }).observe(shots);
}

// The notification in the hero can be answered, like the real one.
document.querySelectorAll("[data-answer]").forEach((button) => {
  button.addEventListener("click", () => {
    const notification = button.closest(".notif");
    const status = notification.querySelector("[data-answer-status]");
    notification.classList.add("answered");
    notification.querySelector(".notif-actions").hidden = true;
    status.textContent = button.dataset.answer;
    status.focus({ preventScroll: true });
  });
});

const api = "https://api.github.com/repos/Giton22/kyllene";
const json = (url) => fetch(url).then((r) => (r.ok ? r.json() : Promise.reject(r.status)));

if (document.querySelector("[data-release]")) {
  json(`${api}/releases/latest`)
    .then((release) => {
      const date = new Date(release.published_at)
        .toLocaleDateString(pageLanguage === "en" ? "en-GB" : pageLanguage, { day: "numeric", month: "long", year: "numeric" });
      document.querySelectorAll("[data-release]").forEach((el) => { el.textContent = `${release.tag_name}, ${date}`; });
    })
    .catch(() => {});
}

if (document.querySelector("[data-stars]")) {
  json(api)
    .then((repo) => {
      const stars = repo.stargazers_count.toLocaleString(pageLanguage);
      document.querySelectorAll("[data-stars]").forEach((el) => {
        el.textContent = el.dataset.stars.replace("{stars}", stars);
      });
    })
    .catch(() => {});
}
