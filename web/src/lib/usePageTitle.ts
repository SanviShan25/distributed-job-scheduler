import { useEffect } from "react";

const SITE_NAME = "PulseCheck";

/** The description in index.html, used by every page that doesn't give its own. */
const DEFAULT_DESCRIPTION =
  typeof document === "undefined"
    ? ""
    : (document.querySelector<HTMLMetaElement>('meta[name="description"]')?.content ?? "");

/**
 * Sets the browser tab title, which is also the first thing screen readers announce on a new page, and
 * the page's meta description (and their Open Graph copies) for search engines that run the app. The
 * canonical URL is this page's own address without query or fragment (index.html is served for every
 * route, so it can't carry one).
 */
export function usePageTitle(
  title: string,
  description?: string,
  options: { noindex?: boolean } = {},
): void {
  const { noindex = false } = options;
  // Pages that must not appear in search results (e.g. "Page not found", which the server answers with
  // 200 like every app route): a robots meta tag while the page is shown.
  useEffect(() => {
    if (!noindex) return;
    const meta = document.createElement("meta");
    meta.name = "robots";
    meta.content = "noindex";
    document.head.append(meta);
    return () => {
      meta.remove();
    };
  }, [noindex]);

  useEffect(() => {
    const fullTitle = `${title} · ${SITE_NAME}`;
    document.title = fullTitle;
    setMeta('meta[name="description"]', description ?? DEFAULT_DESCRIPTION);
    setMeta('meta[property="og:title"]', fullTitle);
    setMeta('meta[property="og:description"]', description ?? DEFAULT_DESCRIPTION);
    const origin = siteOrigin();
    const url = origin + window.location.pathname;
    upsert("link", "rel", "canonical", "href", url);
    upsert("meta", "property", "og:url", "content", url);
    // Open Graph wants an absolute image URL; index.html can only say "/og-image.png".
    upsert("meta", "property", "og:image", "content", `${origin}/og-image.png`);
  }, [title, description]);
}

/**
 * The site's public origin. The server writes it into index.html's canonical link at runtime (from its configured
 * public address), which can differ from the address in the browser, e.g. behind a proxy or on a second host
 * name. Without that (Vite's dev server), it is this page's own origin.
 */
export function siteOrigin(): string {
  const href = document.head.querySelector<HTMLLinkElement>('link[rel="canonical"]')?.href;
  if (href) {
    try {
      return new URL(href).origin;
    } catch {
      // fall through
    }
  }
  return window.location.origin;
}

function upsert(tag: "link" | "meta", key: string, value: string, attr: string, content: string) {
  let element = document.head.querySelector(`${tag}[${key}="${value}"]`);
  if (!element) {
    element = document.createElement(tag);
    element.setAttribute(key, value);
    document.head.append(element);
  }
  element.setAttribute(attr, content);
}

function setMeta(selector: string, content: string): void {
  document.querySelector<HTMLMetaElement>(selector)?.setAttribute("content", content);
}
