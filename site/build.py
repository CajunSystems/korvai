#!/usr/bin/env python3
"""Builds the website into build/site. Each page is made twice from the same Markdown: as HTML and as Markdown."""

import hashlib
import html
import json
import re
import shutil
import sys
from pathlib import Path
from urllib.parse import urlparse

from markdown_it import MarkdownIt

from pages import CONTENT, GROUPS, PAGES, REPO_URL, ROOT, SITE_URL, source

SITE = ROOT / "site"
OUT = ROOT / "build" / "site"
ABOUT = ("Korvai is a statically typed, effect-native language for the JVM, in which concurrency, actors and supervision "
         "are ordinary effects with swappable handlers.")
e = html.escape


# ---- Code ----

ROW = r"/ ?\{[^{}\n]*(?:,\n[^{}\n]*)*\}|/ [a-z]\b(?=\s*(?:=|[,)]|$))"
KEYWORDS = "fun|val|var|type|record|effect|extern|handle|with|match|return|if|else|true|false|test|property|try|finally|pub|import|resume"
KORVAI = re.compile(
    rf'(?P<com>//[^\n]*)|(?P<str>"(?:\\.|[^"\\\n])*")|(?P<row>{ROW})|(?P<kw>\b(?:{KEYWORDS})\b|\bvalue(?= [A-Z])|\bwhere(?= ))|(?P<ty>\b[A-Z]\w*)|(?P<num>\b\d[\d_]*(?:\.\d+)?)', re.M)
CONSOLE = re.compile(r"^(?P<ps>\$ )(?P<cmd>.*)$", re.M)


def colour(code: str, pattern) -> str:
    out, at = [], 0
    for m in pattern.finditer(code):
        out.append(e(code[at:m.start()], False))
        at = m.end()
        for k, v in m.groupdict().items():
            if v is not None:
                # What goes on in the next line starts again there, after the spaces.
                out.append(re.sub(r"\n( *)", rf'</span>\n\1<span class="{k}">', f'<span class="{k}">{e(v, False)}</span>'))
    return "".join(out) + e(code[at:], False)


def numbered(body: str, file: str, first: int, last: int, whole: range) -> str:
    """Lines of an example. The first block of it on a page has the lines `whole`, and later ones lead to where they are in there."""
    here = range(first, last + 1)
    name = file.removesuffix(".krv")
    lines = [f'<span class="line" data-n="{n}"{f""" id="{name}-{n}" """.rstrip() if here == whole else ""}>{l}</span>' for n, l in enumerate(body.split("\n"), first)]
    where = e(file) + ("" if here == whole and first == 1 else f", line {first}" if first == last else f", lines {first} to {last}")
    if here != whole and first in whole:
        where = f'<a href="#{name}-{first}">{where}</a>'
    return f'<div class="code korvai lines"><p class="where">{where}</p><pre tabindex="0"><code>' + "\n".join(lines) + "</code></pre></div>\n"


def code_block(info: str, code: str, seen: dict[str, range]) -> str:
    lang = (info.split() or ["text"])[0]
    pattern = {"korvai": KORVAI, "console": CONSOLE}.get(lang)
    body = colour(code.rstrip("\n"), pattern) if pattern else e(code.rstrip("\n"), False)
    if m := re.search(r"(\S+\.krv):(\d+)-(\d+)", info):
        first, last = int(m[2]), int(m[3])
        return numbered(body, m[1], first, last, seen.setdefault(m[1], range(first, last + 1)))
    # The scrolling box has to be reachable by keyboard.
    return f'<div class="code {lang}"><pre tabindex="0"><code>{body}</code></pre></div>\n'


# ---- Pages ----

def slugify(text: str) -> str:
    return re.sub(r"\s", "-", re.sub(r"[^\w\s-]", "", text.lower()).strip())


MOVING = set(re.findall(r"^  async (\w+)\(s\)", (SITE / "assets" / "motion.js").read_text(), re.M))


def scene(name: str) -> tuple[str, str]:
    text, body = re.match(r"<!-- (.*?) -->\n(.*)", (SITE / "scenes" / f"{name}.html").read_text(), re.S).groups()
    # Those without anything that moves are drawings.
    kind = f'class="scene" data-scene="{name}"' if name in MOVING else f'class="drawing {name}"'
    figure = (f'<figure {kind}><div class="stage" role="img" aria-label="{e(text)}">{body}</div>'
              f'<figcaption>{"<button type=\"button\" hidden>Replay</button>" if name in MOVING else ""}<p>{e(text, False)}</p></figcaption></figure>')
    return text, figure


PICTURE = re.compile(r"!\[([^\]]*)\]\((images/[\w-]+\.svg)\)")


def picture(text: str, file: str) -> str:
    """A drawing out of docs/. It has colours of its own for GitHub, and gets those of the site in here."""
    return (f'<figure class="drawing"><div class="stage picture" role="img" tabindex="0" aria-label="{e(text)}">{(ROOT / "docs" / file).read_text()}</div>'
            f'<figcaption><p>{e(text, False)}</p></figcaption></figure>')


class Page:
    def __init__(self, slug, title, path, about):
        self.slug, self.title, self.about = slug, title, about
        self.home = slug == "index"
        self.text = source(path)
        self.up = "" if self.home else "../"
        self.url = f"{SITE_URL}/" if self.home else f"{SITE_URL}/{slug}/"
        self.heads, self.search, self.moves = [], [], self.home

    def markdown(self) -> str:
        """For agents: no directives, only text and code."""
        t = re.sub(r"^```korvai[^\n]*$", "```korvai", self.text, flags=re.M)
        t = re.sub(r"^```(?:output[^\n]*|prompt)$", "```text", t, flags=re.M)
        t = re.sub(r"^```console skip$", "```console", t, flags=re.M)
        t = t.replace("{{motion weave}}\n\n", "")
        t = re.sub(r"\{\{motion (\w+)\}\}", lambda m: scene(m[1])[0], t)
        t = PICTURE.sub(r"\1", t)
        return t.rstrip() + f"\n\n---\n\nAll pages of the Korvai documentation: {SITE_URL}/llms.txt\n"

    def link(self, href: str) -> str:
        if m := re.fullmatch(r"([\w-]+)\.md(#.*)?", href):
            return f"{self.up}{'' if m[1] == 'index' else m[1] + '/'}{m[2] or ''}" or "./"
        return href

    def html(self) -> str:
        md = MarkdownIt("commonmark", {"html": False, "typographer": True}).enable(["table", "smartquotes"])
        tokens = md.parse(self.text)
        seen = {}
        for i, t in enumerate(tokens):
            if t.type == "heading_open":
                text = "".join(c.content for c in tokens[i + 1].children)
                slug = slugify(text)
                seen[slug] = seen.get(slug, -1) + 1
                slug += f"-{seen[slug]}" if seen[slug] else ""
                t.attrSet("id", slug)
                self.heads.append((int(t.tag[1]), slug, text))
                self.search.append([text, slug if t.tag != "h1" else "", ""])
            elif t.type in ("inline", "fence") and "{{motion" not in t.content and self.search and tokens[i - 1].type != "heading_open":
                self.search[-1][2] += " " + ("".join(c.content or " " for c in t.children) if t.children else t.content)
            for c in t.children or []:
                if c.type == "link_open":
                    c.attrSet("href", self.link(c.attrGet("href")))
        shown = {}
        md.renderer.rules["fence"] = lambda ts, i, *_: code_block(ts[i].info, ts[i].content, shown)
        md.add_render_rule("table_open", lambda *_: '<div class="table" tabindex="0"><table>\n')
        md.add_render_rule("table_close", lambda *_: "</table></div>\n")
        if self.home:
            return self.landing(md, tokens)
        for i, t in enumerate(tokens):
            if t.type == "inline" and (m := re.fullmatch(r"\{\{motion (\w+)\}\}", t.content)):
                tokens[i - 1:i + 2] = [type(t)("html_block", "", 0, content=scene(m[1])[1])]
                self.moves |= m[1] in MOVING
            elif t.type == "inline" and (m := PICTURE.fullmatch(t.content)):
                tokens[i - 1:i + 2] = [type(t)("html_block", "", 0, content=picture(*m.groups()))]
        body = md.renderer.render(tokens, md.options, {})
        tools = f'<p class="tools"><a href="../{self.slug}.md">View as Markdown</a></p>'
        return body.replace("</h1>\n", f"</h1>\n{tools}\n", 1)

    def landing(self, md, tokens) -> str:
        """Each section has what it says on one side and what it shows, the code, on the other. The first shows the program."""
        render = lambda ts: md.renderer.render(ts, md.options, {})
        starts = [i for i, t in enumerate(tokens) if t.type == "heading_open" and t.tag == "h2"] + [len(tokens)]
        out = []
        for a, b in zip([0] + starts, starts):
            says, shows, i, weave, wide = [], [], a, False, ""
            while i < b:
                if tokens[i].type == "fence":
                    shows.append(tokens[i])
                elif tokens[i].type == "paragraph_open" and tokens[i + 1].content == "{{motion weave}}":
                    weave = True
                    i += 2
                elif tokens[i].type == "paragraph_open" and (m := re.fullmatch(r"\{\{motion (\w+)\}\}", tokens[i + 1].content)):
                    out_scene = scene(m[1])[1]
                    if m[1] == "cloth":
                        wide = out_scene
                    else:
                        says.append(type(tokens[i])("html_block", "", 0, content=out_scene))
                    i += 2
                else:
                    says.append(tokens[i])
                i += 1
            show = f'<div class="show">{render(shows)}</div>' if shows else ""
            if a == 0:
                intro = re.sub(r"<p>(<a [^>]*>[^<]*</a>) (<a [^>]*>[^<]*</a>)</p>", r'<p class="actions">\1\2</p>', render(says))
                out.append(f'<div class="hero"><div class="intro">{intro}</div>{show}</div>')
                continue
            slug = tokens[a].attrGet("id")
            if wide:
                out.append(f'<section class="part whole" aria-labelledby="{slug}"><div class="say">{render(says)}</div>{wide}</section>')
                continue
            if weave:
                out.append(f'<section class="part" aria-labelledby="{slug}">{self.weave(render(says))}</section>')
                continue
            out.append(f'<section class="part" aria-labelledby="{slug}"><div class="say">{render(says)}</div>{show}</section>')
        return "\n".join(out)

    def weave(self, body: str) -> str:
        """A section with a table of functions and effects, which becomes a drawing. The paragraph after the table is its caption."""
        says, table, caption = re.match(r'(.*)<div class="table" tabindex="0">(<table>.*</table>)</div>\s*<p>(.*)</p>', body, re.S).groups()
        # Rows become grids on small screens, which would cost the table its roles, so it states them.
        table = table.replace("<table>", '<table class="weave" role="table">').replace("<tr>", '<tr role="row">')
        table = table.replace("<thead>", '<thead role="rowgroup">').replace("<tbody>", '<tbody role="rowgroup">')
        table = table.replace("<th></th>", '<td role="cell"></td>').replace("<th>", '<th role="columnheader" scope="col">')
        rows = table.split('<tr role="row">')
        for r, row in enumerate(rows[2:]):
            cells = re.findall(r"<td>(.*?)</td>", row)
            first = next(i for i, c in enumerate(cells[1:]) if c)
            line = [f'<th role="rowheader" scope="row">{cells[0]}</th>']
            for c, what in enumerate(cells[1:]):
                kind = " ".join(filter(None, [what, "starts" if c == first else ""]))
                line.append(f'<td role="cell" class="{kind}" style="--at:{r * 1.2 + c - first:g}"><span>{what}</span></td>')
            rows[r + 2] = "\n" + "\n".join(line) + "\n</tr>\n" + ("</tbody></table>" if r == len(rows) - 3 else "")
        table = '<tr role="row">'.join(rows)
        return f'<div class="say">{says}</div><figure class="map">{table}<figcaption>{caption}</figcaption></figure>'


# ---- What stands around a page ----

def menu(page: Page) -> str:
    out = []
    for group, pages in GROUPS:
        items = []
        for slug, title, _, _ in pages:
            here = slug == page.slug
            inner = "".join(f'<li><a href="#{s}">{e(t, False)}</a></li>' for level, s, t in page.heads if level == 2) if here else ""
            current = ' aria-current="page"' if here else ""
            items.append(f'<li><a href="{page.up}{slug}/"{current}>{title}</a>{f"<ul>{inner}</ul>" if inner else ""}</li>')
        out.append(f"<p>{group}</p><ul>{''.join(items)}</ul>")
    return "".join(out)


def shell(page: Page, body: str, version: str) -> str:
    up = page.up
    title = "Korvai: see every effect in the type" if page.home else f"{page.title} · Korvai"
    data = {"@context": "https://schema.org", "url": page.url, "description": page.about}
    if page.home:
        data |= {"@type": "SoftwareSourceCode", "name": "Korvai", "codeRepository": REPO_URL, "runtimePlatform": "JVM"}
    else:
        data |= {"@type": "TechArticle", "headline": page.title, "isPartOf": f"{SITE_URL}/"}
    main = body
    if not page.home:
        order = [p[0] for p in PAGES]
        i = order.index(page.slug)
        near = [f'<a rel="{rel}" href="../{PAGES[j][0]}/"><span>{word}</span>{PAGES[j][1]}</a>'
                for rel, word, j in (("prev", "Previous", i - 1), ("next", "Next", i + 1)) if 0 <= j < len(order)]
        main = (f'<nav class="side" aria-label="Documentation">{menu(page)}</nav>'
                f'<article class="doc">{body}<nav class="near" aria-label="Nearby pages">{"".join(near)}</nav></article>')
    scenes = f'<script type="module" src="{up}assets/motion.js?{version}"></script>' if page.moves else ""
    return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{title}</title>
<meta name="description" content="{e(page.about)}">
<link rel="canonical" href="{page.url}">
<link rel="alternate" type="text/markdown" href="{up}{page.slug}.md" title="This page as Markdown">
<link rel="alternate" type="text/plain" href="{up}llms.txt" title="Index for language models">
<meta property="og:title" content="{title}">
<meta property="og:description" content="{e(page.about)}">
<meta property="og:url" content="{page.url}">
<meta property="og:image" content="{SITE_URL}/assets/korvai-avatar-512.png">
<meta name="color-scheme" content="light dark">
<link rel="icon" href="{up}assets/favicon.svg" type="image/svg+xml">
<link rel="icon" href="{up}assets/favicon.ico" sizes="32x32">
<link rel="apple-touch-icon" href="{up}assets/apple-touch-icon.png">
<link rel="preload" href="{up}assets/fonts/atkinson-next.woff2" as="font" type="font/woff2" crossorigin>
<link rel="stylesheet" href="{up}assets/tokens.css?{version}">
<link rel="stylesheet" href="{up}assets/style.css?{version}">
<script type="application/ld+json">{json.dumps(data)}</script>
<script type="module" src="{up}assets/site.js?{version}"></script>
{scenes}
</head>
<body class="{'home' if page.home else 'docs'}" data-up="{up}">
<a class="skip" href="#main">Skip to content</a>
<header class="top">
<a class="brand" href="{up or './'}"><picture><source media="(prefers-color-scheme: dark)" srcset="{up}assets/korvai-logo-dark.svg"><img src="{up}assets/korvai-logo.svg" alt="Korvai" width="129" height="32"></picture></a>
<button class="find" type="button" hidden><svg viewBox="0 0 16 16" aria-hidden="true"><circle cx="7" cy="7" r="4.5"/><path d="m10.5 10.5 4 4"/></svg><span>Search docs</span><kbd>Ctrl K</kbd></button>
<nav class="links" aria-label="Main"><a href="{up}tour/">Tour</a><a href="{up}library/">Library</a><a href="{up}agents/">Agents</a><a href="{REPO_URL}">GitHub</a></nav>
<details class="menu"><summary>Menu</summary><nav aria-label="All pages">{menu(page)}<p>Elsewhere</p><ul><li><a href="{REPO_URL}">GitHub</a></li></ul></nav></details>
</header>
<main id="main">
{main}
</main>
<footer class="foot">
<p class="name">Korvai</p>
<p>Korvai (கோர்வை) is how the silk weavers of Kanchipuram interlock a border and a body, so that they hold as one cloth.</p>
<p class="ends"><a href="{REPO_URL}">Source</a><a href="{up}{page.slug}.md">This page as Markdown</a><a href="{up}llms.txt">llms.txt</a></p>
</footer>
</body>
</html>
"""


# ---- Everything ----

def check_links(files: dict[str, str]):
    """Stops the build if a page links to a page or heading that is not there."""
    ids = {f: set(re.findall(r'\bid="([^"]+)"', t)) for f, t in files.items()}
    bad = []
    for f, t in files.items():
        for href in re.findall(r'(?:href|src)="([^"]*)"', t):
            href = html.unescape(href).replace(SITE_URL + "/", "/", 1) if href.startswith(SITE_URL) else html.unescape(href)
            if urlparse(href).scheme:
                continue
            path, _, anchor = href.partition("#")
            path = path.split("?")[0]
            to = (OUT / path.lstrip("/") if path.startswith("/") else (OUT / f).parent / path) if path else OUT / f
            to = to.resolve()
            to = to / "index.html" if to.is_dir() else to
            if not to.exists():
                bad.append(f"{f}: {href} is not there")
            elif anchor and anchor not in ids.get(str(to.relative_to(OUT)), set()):
                bad.append(f"{f}: {href} has no such heading")
    if bad:
        sys.exit("\n".join(bad))


def main():
    shutil.rmtree(OUT, ignore_errors=True)
    shutil.copytree(SITE / "assets", OUT / "assets")
    for name in ("korvai-logo.svg", "korvai-logo-dark.svg", "favicon.svg", "favicon.ico", "apple-touch-icon.png", "korvai-avatar-512.png"):
        shutil.copy(ROOT / "assets/logo" / name, OUT / "assets")
    shutil.copytree(ROOT / "examples", OUT / "examples")
    shutil.move(OUT / "assets/install.sh", OUT / "install.sh")
    version = hashlib.sha256(b"".join(p.read_bytes() for p in sorted((SITE / "assets").glob("*.*")))).hexdigest()[:8]
    motion = OUT / "assets/motion.js"
    motion.write_text(motion.read_text().replace('"./cloth.js"', f'"./cloth.js?{version}"'))

    pages = [Page("index", "Korvai", CONTENT / "index.md", ABOUT)] + [Page(*p) for p in PAGES]
    files, search = {}, []
    for p in pages:
        body = p.html()
        name = "index.html" if p.home else f"{p.slug}/index.html"
        files[name] = shell(p, body, version)
        (OUT / name).parent.mkdir(exist_ok=True)
        (OUT / name).write_text(files[name])
        (OUT / f"{p.slug}.md").write_text(p.markdown())
        if not p.home:
            search += [{"page": p.title, "head": h, "url": f"{p.slug}/" + (f"#{s}" if s else ""), "text": " ".join(x.split())} for h, s, x in p.search]
    (OUT / "search.json").write_text(json.dumps(search, separators=(",", ":")))

    index = [f"# Korvai\n\n> {ABOUT}\n",
             "Korvai is new and probably not in your training data. Before writing Korvai, read the page For AI agents. "
             "After every change run `korvai check --json <file>`, which prints errors with their fixes.\n"]
    # What an agent needs most comes first.
    first = next(p for p in PAGES if p[0] == "agents")
    index.append(f"## Start here\n\n- [{first[1]}]({SITE_URL}/{first[0]}.md): {first[3]}\n- [Everything in one file]({SITE_URL}/llms-full.txt): All pages below, joined.\n")
    for group, ps in GROUPS:
        index.append(f"## {group}\n\n" + "".join(f"- [{t}]({SITE_URL}/{s}.md): {a}\n" for s, t, _, a in ps if s != "agents"))
    index.append(f"## Optional\n\n- [Source code]({REPO_URL}): The compiler, runtime and standard library.\n")
    (OUT / "llms.txt").write_text("\n".join(index))
    full = [f"# Korvai: the whole documentation\n\n> {ABOUT}\n"]
    for p in sorted(pages[1:], key=lambda p: p.slug != "agents"):
        text = re.sub(r"\]\(([\w-]+\.md)", rf"]({SITE_URL}/\1", p.markdown().rsplit("\n---\n", 1)[0])
        full.append(f"<page url=\"{SITE_URL}/{p.slug}.md\">\n\n{text.strip()}\n\n</page>\n")
    (OUT / "llms-full.txt").write_text("\n".join(full))

    (OUT / "sitemap.xml").write_text(
        '<?xml version="1.0" encoding="UTF-8"?>\n<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n'
        + "".join(f"<url><loc>{p.url}</loc></url>\n" for p in pages) + "</urlset>\n")
    (OUT / "robots.txt").write_text(f"User-agent: *\nAllow: /\n\nSitemap: {SITE_URL}/sitemap.xml\n")

    # Shown for any address, so its links cannot be relative.
    lost = Page("index", "Korvai", CONTENT / "index.md", "There is no page at this address.")
    base = urlparse(SITE_URL).path + "/"
    lost.home, lost.up = True, base
    page = shell(lost, '<div class="lost"><h1>There is no page here</h1><p>It may have moved. Search the docs, or start from the '
                 f'<a href="{base}">front page</a>.</p></div>', version)
    page = re.sub(r"<title>.*?</title>", "<title>Not found · Korvai</title>", page)
    page = re.sub(r'<link rel="canonical".*\n|<script type="application/ld\+json">.*\n|<script[^>]*motion\.js.*\n', "", page)
    (OUT / "404.html").write_text(page)

    check_links(files)
    print(f"built {OUT.relative_to(ROOT)}: {len(pages)} pages")


if __name__ == "__main__":
    main()
