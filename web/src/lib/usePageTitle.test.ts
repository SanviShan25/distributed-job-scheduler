import { renderHook } from "@testing-library/react";
import { afterEach, describe, expect, it } from "vitest";

import { siteOrigin, usePageTitle } from "./usePageTitle";

function head(selector: string): Element | null {
  return document.head.querySelector(selector);
}

describe("siteOrigin and usePageTitle", () => {
  afterEach(() => {
    document.head.querySelectorAll('link[rel="canonical"], meta[property^="og:"]').forEach((e) => {
      e.remove();
    });
  });

  it("uses the page's own origin when the server sent no canonical link (Vite dev server)", () => {
    expect(siteOrigin()).toBe(window.location.origin);
  });

  it("uses the public origin the server wrote into the canonical link", () => {
    const link = document.createElement("link");
    link.rel = "canonical";
    link.href = "https://pulsecheck-demo.onrender.com/";
    document.head.append(link);

    expect(siteOrigin()).toBe("https://pulsecheck-demo.onrender.com");

    renderHook(() => {
      usePageTitle("Log in");
    });
    const path = window.location.pathname;
    expect(head('link[rel="canonical"]')?.getAttribute("href")).toBe(
      `https://pulsecheck-demo.onrender.com${path}`,
    );
    expect(head('meta[property="og:url"]')?.getAttribute("content")).toBe(
      `https://pulsecheck-demo.onrender.com${path}`,
    );
    expect(head('meta[property="og:image"]')?.getAttribute("content")).toBe(
      "https://pulsecheck-demo.onrender.com/og-image.png",
    );
  });
});
