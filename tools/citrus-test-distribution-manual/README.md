# Citrus Test Distribution manual

This module holds the documentation for Citrus Test Distribution: the user manual, including the CTD Web UI chapter with dashboard screenshots. These docs are kept out of the main Citrus manual in `src/manual`.

The same sources are rendered in two places:

| Output | Built by | Where it shows up |
|---|---|---|
| Standalone manual | this module | `target/generated-docs/index.html` |
| Web UI help page | [`citrus-test-distribution-ui`](../citrus-test-distribution-ui/pom.xml) | `/ui/help/index.html` on a coordinator, opened from **Help** in the dashboard sidebar |

## Files

All sources are in `src/main/asciidoc`:

| File | Purpose |
|---|---|
| `index.adoc` | The manual: introduction and key concepts, architecture, quickstart and build host settings, coordinator, Web UI, workers, placement annotations and external resources, with appendices for internals, developing Citrus itself with CTD, and modules. |
| `web-ui.adoc` | The "CTD Web UI" chapter: a page-by-page tour of the dashboard with screenshots, followed on each page by its reference details (counts, filters, URL hashes, pool capabilities, registration keys, usage sampling). `index.adoc` includes it. |
| `docinfo.html` | Styles used by both outputs: heading colours, the branded intro box and the screenshot frames. |
| `index-docinfo.html` | Used only by the help page. Loads the dashboard theme (`../theme.css`) plus `guide.css` and `guide.js`. |
| `images/ctd/` | Screenshots, the wordmark and `architecture.svg`, the architecture and execution flow diagram. Both outputs copy the PNG and SVG files next to the HTML. |

The help page's look and sidebar come from [`guide.css`](../citrus-test-distribution-ui/src/main/resources/META-INF/resources/dist-ui/help/guide.css) and [`guide.js`](../citrus-test-distribution-ui/src/main/resources/META-INF/resources/dist-ui/help/guide.js) in the UI module. The script follows the dark or light theme chosen in the dashboard, adds icons to the sidebar, highlights the section you are reading, adds the **Sections** menu on phones and starts the architecture walkthrough.

## Build

From the repository root:

```bash
# Standalone manual only
./mvnw process-resources -pl tools/citrus-test-distribution-manual

# Manual and Web UI help page
./mvnw process-resources -pl tools/citrus-test-distribution-manual,tools/citrus-test-distribution-ui
```

The help page is packaged into the UI jar under `META-INF/resources/dist-ui/help/`. A coordinator shows changes to it only after it is rebuilt and redeployed.

## Preview the help page

```bash
tools/citrus-test-distribution-manual/preview-help.sh
```

The script builds both modules, serves the UI resources the way the coordinator does and opens <http://localhost:8765/dist-ui/help/index.html?m=1>. The server tells the browser not to cache files, so a reload after a rebuild shows the new version. Press Ctrl+C to stop it.

| Option | Effect |
|---|---|
| `--no-build` | Serve the last build without running Maven. |
| `--port <port>` | Use another port (also `PORT=<port>`). The default is 8765. |

The script needs `python3` and `curl`.

## Editing

- **Section IDs.** IDs are generated without a prefix (`:idprefix:` is empty), so the "Build Sessions" heading gets `#build-sessions`. Prefer explicit anchors such as `[[tools-test-distribution-workers]]` for anything other pages or the dashboard link to. Renaming a heading without an anchor changes its link.
- **Sidebar depth.** The help page lists headings down to level three (`==`, `===` and `====` in `index.adoc`; `=`, `==` and `===` in `web-ui.adoc`, which is included with `leveloffset=+1`). Deeper headings are not in the sidebar.
- **Dashboard icons.** `guide.js` shows a dashboard icon for sections whose IDs match a dashboard screen, such as `overview`, `build-sessions`, `workers` or `worker-pools`. If you rename one of these headings, update the `icons` map in `guide.js` too.
- **Screenshots.** Put images in `images/ctd/` and reference them as `image::ctd/<name>.png[...]`. Mark guide screenshots with the `[.ctd-guide-shot]` role so they get the framed style.
- **Architecture diagram and walkthrough.** `images/ctd/architecture.svg` is hand-written SVG with its own dark background, so it reads the same in both themes and in the standalone manual. On the help page, [`flow-player.js`](../citrus-test-distribution-ui/src/main/resources/META-INF/resources/dist-ui/help/flow-player.js) inlines it and turns it into a step-by-step walkthrough with play, pause, step buttons and captions. The player finds the diagram's parts by their `data-part` names and moves packets along elements marked `data-path`. When you change the diagram, keep those names, the numbered badges, the *Execution flow* list in `index.adoc` and the `STEPS` in `flow-player.js` in step.
- **No external resources.** The help page is served by the coordinator, which may have no internet access. The UI build turns off web fonts and icon fonts. Don't add a source highlighter, remote images or CDN links.
- **Tables and code.** Wide tables and code blocks scroll sideways on phones. Check long tables in the preview at a phone width.
- **Tests.** The Playwright test [`dashboard-help.screenplay.spec.ts`](../citrus-test-distribution-ui/tests/screenplay/dashboard-help.screenplay.spec.ts) opens the help page from the dashboard. It checks the page title, that the sidebar links match the headings, the theme switch and the phone menu. Update it when you change headings or anchors it uses.

## Related

- [Docker setup and quickstart](../citrus-test-distribution/docker/README.md)
- [Citrus manual](../../src/manual/index.adoc). The Test Distribution chapter used to live there.
