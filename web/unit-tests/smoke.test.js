// SPDX-License-Identifier: LicenseRef-PolyForm-Internal-Use-1.0.0
// Copyright (C) 2006-2026 DIY Accounting Limited

import { describe, it, expect, beforeAll, afterAll } from "vitest";
import { createServer } from "node:http";
import { readFileSync, existsSync } from "node:fs";
import { join, extname, resolve, sep } from "node:path";

const PUBLIC_DIR = resolve(process.cwd(), "web/www.diyaccounting.co.uk/public");

const MIME_TYPES = {
  ".html": "text/html",
  ".css": "text/css",
  ".js": "application/javascript",
  ".json": "application/json",
  ".xml": "application/xml",
  ".txt": "text/plain",
  ".ico": "image/x-icon",
  ".svg": "image/svg+xml",
  ".png": "image/png",
};

let server;
let baseUrl;

beforeAll(async () => {
  server = createServer((req, res) => {
    const urlPath = req.url === "/" ? "/index.html" : req.url;
    const pathname = new URL(urlPath, "http://127.0.0.1").pathname;
    const filePath = resolve(PUBLIC_DIR, "." + decodeURIComponent(pathname));
    if (!filePath.startsWith(PUBLIC_DIR + sep) || !existsSync(filePath)) {
      res.writeHead(404, { "Content-Type": "text/plain" });
      res.end("Not Found");
      return;
    }
    const ext = extname(filePath);
    const contentType = MIME_TYPES[ext] || "application/octet-stream";
    res.writeHead(200, { "Content-Type": contentType });
    res.end(readFileSync(filePath));
  });
  await new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const { port } = server.address();
      baseUrl = `http://127.0.0.1:${port}`;
      resolve();
    });
  });
});

afterAll(() => {
  if (server) server.close();
});

describe("Smoke test — local server renders pages", () => {
  it("index.html returns 200 and contains site name", async () => {
    const res = await fetch(`${baseUrl}/`);
    expect(res.status).toBe(200);
    const html = await res.text();
    expect(html).toContain("DIY Accounting");
  });

  it("index.html contains navigation buttons", async () => {
    const res = await fetch(`${baseUrl}/`);
    const html = await res.text();
    expect(html).toContain("Spreadsheets");
    expect(html).toContain("Submit");
  });

  it("about.html returns 200 and contains company name", async () => {
    const res = await fetch(`${baseUrl}/about.html`);
    expect(res.status).toBe(200);
    const html = await res.text();
    expect(html).toContain("DIY Accounting Limited");
  });

  it("non-existent page returns 404", async () => {
    const res = await fetch(`${baseUrl}/does-not-exist.html`);
    expect(res.status).toBe(404);
  });

  it("robots.txt returns 200", async () => {
    const res = await fetch(`${baseUrl}/robots.txt`);
    expect(res.status).toBe(200);
    const text = await res.text();
    expect(text).toContain("User-agent");
  });

  it("microsoft-identity-association.json returns JSON naming the Submit application", async () => {
    const res = await fetch(`${baseUrl}/.well-known/microsoft-identity-association.json`);
    expect(res.status).toBe(200);
    expect(res.headers.get("content-type")).toContain("application/json");
    expect(await res.json()).toEqual({
      associatedApplications: [{ applicationId: "4de37573-a5fb-431b-b3c5-0a4563ca529d" }],
    });
  });

  it("poppy.json names the organisation with https URLs and no sign-in", async () => {
    const res = await fetch(`${baseUrl}/.well-known/poppy.json`);
    expect(res.status).toBe(200);
    expect(res.headers.get("content-type")).toContain("application/json");
    const poppy = await res.json();
    expect(poppy.protocol_version).toBe("1.0");
    expect(poppy.organization.domain).toBe("diyaccounting.co.uk");
    expect(poppy.organization.name).toBeTruthy();
    const logo = new URL(poppy.organization.logo_uri);
    expect(logo.protocol).toBe("https:");
    expect(existsSync(resolve(PUBLIC_DIR, "." + logo.pathname))).toBe(true);
    expect(poppy.web).toEqual({});
    expect(poppy.auth).toBeUndefined();
    expect(poppy.tasks).toBeUndefined();
    expect(poppy.apis).toBeUndefined();
  });

  it("oauth-protected-resource names the resource and no authorization server", () => {
    const metadata = JSON.parse(readFileSync(join(PUBLIC_DIR, ".well-known/oauth-protected-resource"), "utf8"));
    expect(new URL(metadata.resource).protocol).toBe("https:");
    expect(metadata.resource).toBe("https://diyaccounting.co.uk");
    expect(metadata.authorization_servers).toBeUndefined();
  });

  it("gateway.css returns 200", async () => {
    const res = await fetch(`${baseUrl}/gateway.css`);
    expect(res.status).toBe(200);
  });
});
