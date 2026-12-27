// Search and copying. Everything else on the site works without this file.
const up = document.body.dataset.up;
const make = (tag, props = {}, ...children) => {
  const el = Object.assign(document.createElement(tag), props);
  el.append(...children);
  return el;
};

// ---- Copying ----

function copier(label, text) {
  const button = make("button", { type: "button", className: "copy", textContent: label });
  let timer;
  button.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(await text());
      button.textContent = "Copied";
    } catch {
      button.textContent = "Not copied";
    }
    button.dataset.done = "";
    clearTimeout(timer);
    timer = setTimeout(() => { button.textContent = label; delete button.dataset.done; }, 2500);
  });
  return button;
}

for (const block of document.querySelectorAll(".code:not(.output)")) {
  const code = block.querySelector("code");
  // Of a console, only what was typed.
  const typed = [...block.querySelectorAll(".cmd")].map(c => c.textContent).join("\n");
  block.append(copier(block.classList.contains("prompt") ? "Copy prompt" : "Copy", () => typed || code.textContent));
}

const tools = document.querySelector(".tools");
if (tools) {
  const button = copier("Copy as Markdown", () => fetch(tools.querySelector("a").href).then(r => r.ok ? r.text() : Promise.reject()));
  button.className = "plain";
  tools.append(button);
}

const menu = document.querySelector(".menu");
menu.addEventListener("click", e => { if (e.target.closest("a")) menu.open = false; });
menu.addEventListener("keydown", e => {
  if (e.key === "Escape" && menu.open) { menu.open = false; menu.querySelector("summary").focus(); }
});

// ---- Search ----

const find = document.querySelector(".find");
const mac = /Mac|iPhone|iPad/.test(navigator.platform);
find.hidden = false;
find.querySelector("kbd").textContent = mac ? "⌘ K" : "Ctrl K";

const input = make("input", { type: "search", placeholder: "Search the docs", autocomplete: "off", spellcheck: false });
const list = make("ul", { id: "found" });
const note = make("p");
const dialog = make("dialog", { className: "search" }, input, note, list);
for (const [k, v] of Object.entries({ role: "combobox", "aria-label": "Search the docs", "aria-controls": "found", "aria-expanded": "false", "aria-autocomplete": "list" })) input.setAttribute(k, v);
list.setAttribute("role", "listbox");
list.setAttribute("aria-label", "Results");
note.setAttribute("role", "status");
dialog.setAttribute("aria-label", "Search");
document.body.append(dialog);

let entries, picked = 0;

/** For comparing: the pages have curly quotes, and people type either kind. Every character stays in its place. */
const plain = s => s.toLowerCase().replace(/[‘’]/g, "'").replace(/[“”]/g, '"');

function results(query) {
  const words = plain(query).split(/\s+/).filter(Boolean);
  if (!words.length) return [];
  return entries.map(e => {
    const head = plain(e.head), text = plain(e.text);
    let score = 0;
    for (const w of words) {
      if (head === w) score += 12;
      else if (head.includes(w)) score += 6;
      else if (text.includes(w)) score += 1 + Math.min(3, text.split(w).length / 4);
      else return null;
    }
    // The pages that explain come before those that keep the history.
    return { e, score: /^(spec-review|compiler)\//.test(e.url) ? score / 3 : score };
  }).filter(Boolean).sort((a, b) => b.score - a.score).slice(0, 12).map(r => r.e);
}

function pick(i) {
  const items = [...list.children];
  picked = items.length ? (i + items.length) % items.length : 0;
  items.forEach((li, n) => li.setAttribute("aria-selected", n === picked));
  items[picked]?.scrollIntoView({ block: "nearest" });
  input.setAttribute("aria-activedescendant", items[picked]?.id ?? "");
}

function show() {
  if (!entries) return;
  const query = input.value.trim(), found = results(query);
  const first = plain(query).split(/\s+/)[0];
  list.replaceChildren(...found.map((e, i) => {
    const at = Math.max(0, plain(e.text).indexOf(first) - 30);
    const link = make("a", { href: up + e.url, tabIndex: -1 },
      make("b", { textContent: e.head === e.page ? e.page : `${e.page}: ${e.head}` }),
      make("span", { textContent: (at ? "…" : "") + e.text.slice(at, at + 140) }));
    const li = make("li", { id: `found-${i}` }, link);
    li.setAttribute("role", "option");
    return li;
  }));
  list.hidden = !found.length;
  note.hidden = !!found.length;
  note.textContent = query ? `Nothing matches “${query}”. Try one word, such as an effect or a method.` : "Search for an effect, a method or an idea, such as “mailbox”.";
  input.setAttribute("aria-expanded", String(!!found.length));
  pick(0);
}

async function open() {
  if (dialog.open) return;
  dialog.showModal();
  input.select();
  if (!entries) {
    note.textContent = "Loading…";
    try {
      const r = await fetch(up + "search.json");
      if (!r.ok) throw r.status;
      entries = await r.json();
    } catch {
      note.textContent = "The search index did not load. Check the connection, then open search again.";
      return;
    }
  }
  show();
}

find.addEventListener("click", open);
input.addEventListener("input", show);
dialog.addEventListener("click", e => { if (e.target === dialog || e.target.closest("a")) dialog.close(); });
addEventListener("keydown", e => {
  if ((mac ? e.metaKey : e.ctrlKey) && e.key.toLowerCase() === "k") {
    e.preventDefault();
    dialog.open ? dialog.close() : open();
  }
});
input.addEventListener("keydown", e => {
  if (e.key === "ArrowDown" || e.key === "ArrowUp") {
    e.preventDefault();
    pick(picked + (e.key === "ArrowDown" ? 1 : -1));
  } else if (e.key === "Enter") {
    list.children[picked]?.querySelector("a").click();
  }
});
