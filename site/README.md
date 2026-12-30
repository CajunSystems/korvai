# The website

Static pages for people, and the same pages as Markdown for AI agents. Both are made from `content/` and from `docs/`,
`examples/` and the prelude, so there is one source for each fact.

```bash
pip install -r site/requirements.txt
```

```bash
python3 site/build.py && python3 -m http.server -d build/site
```

`python3 site/check.py` compiles every program on the site, compares the code in the main `README.md` with its example, and compares every output that a page quotes with what Korvai
prints. It needs `./gradlew installDist` first. The words after ```` ```korvai ```` that tell it what to do are explained at the top of the file.

| Path | What it is |
| --- | --- |
| `pages.py` | The list of pages, and what is filled in from the repository |
| `build.py` | Makes `build/site`: HTML, Markdown, `llms.txt`, `llms-full.txt`, the search index and the sitemap. Stops at a broken link |
| `content/` | The pages. `index.md` is the front page |
| `scenes/`, `assets/motion.js` | The animated diagrams: how each ends, and how it gets there |
| `assets/cloth.js`, `assets/cloth.webp` | The woven cloth, drawn with WebGL, and a picture of its end for browsers without it |
| `assets/tokens.css` | Colours, type and spacing |

`.github/workflows/site.yml` publishes it from `main` to GitHub Pages. `SITE_URL` sets another address.
