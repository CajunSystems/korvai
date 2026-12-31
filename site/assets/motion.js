// The scenes that move. Without this file, or with reduced motion, each shows how it ends, with the whole
// story below it. A scene plays once when it comes into view, and can be paused and replayed.
import { cloth, LENGTH, REST } from "./cloth.js";

const still = matchMedia("(prefers-reduced-motion: reduce)");

class Stage {
  constructor(figure) {
    this.el = figure.querySelector(".stage");
    this.caption = figure.querySelector("figcaption p");
    this.button = figure.querySelector("button");
  }
  get(id) { return this.el.querySelector(`[data-id="${id}"]`); }
  set(id, text) { this.get(id).querySelector("[data-v]").textContent = text; }
  on(id, name, yes = true) { this.get(id).classList.toggle(name, yes); }
  say(text) { this.caption.textContent = text; }

  /** Waiting is an animation too, so that pausing the stage pauses everything. Cancelling it ends the scene. */
  wait(ms) { return this.el.animate([{}, {}], { duration: ms }).finished; }

  async fly(from, to, label) {
    const token = document.createElement("span");
    token.className = "token";
    token.textContent = label;
    this.el.append(token);
    const at = id => {
      const a = this.get(id), b = a.getBoundingClientRect(), s = this.el.getBoundingClientRect();
      return { x: b.x - s.x + b.width / 2, y: b.y - s.y + b.height / 2, w: b.width / 2, h: b.height / 2 };
    };
    const [a, b] = [at(from), at(to)];
    const [dx, dy] = [b.x - a.x, b.y - a.y], [w, h] = [token.offsetWidth / 2, token.offsetHeight / 2];
    // The share of the way at which the token is clear of a box, so that it never hides one.
    const clear = box => Math.min(0.5, Math.min((box.w + w + 4) / Math.abs(dx || 1e-9), (box.h + h + 4) / Math.abs(dy || 1e-9)));
    const place = f => `translate(${a.x + dx * f - w}px, ${a.y + dy * f - h}px)`;
    const [start, end] = [clear(a), 1 - clear(b)];
    const frames = still.matches
      ? [{ transform: place(0.5), opacity: 0 }, { transform: place(0.5), opacity: 1, offset: 0.2 }, { transform: place(0.5), opacity: 1, offset: 0.8 }, { transform: place(0.5), opacity: 0 }]
      : [{ transform: place(start), opacity: 0 }, { opacity: 1, offset: 0.15 }, { opacity: 1, offset: 0.85 }, { transform: place(end), opacity: 0 }];
    try {
      await token.animate(frames, { duration: 1000, easing: "cubic-bezier(0.65, 0, 0.35, 1)", fill: "both" }).finished;
    } finally {
      token.remove();
    }
  }
}

const scenes = {
  // The clock is an animation as well, so that the button pauses the cloth with everything else.
  async cloth(s) {
    const says = [
      [0, "The gold border is already locked into the maroon body."],
      [1.2, "Now the mark is woven in, a row at a time: white from the left, gold from the right."],
      [6.4, "Where they cross, each row holds both."],
    ];
    // To weave it again, the mark is unpicked first.
    const unpick = s.woven && !still.matches ? 1.6 : 0;
    s.woven = true;
    const clock = s.el.animate([{}, {}], { duration: (LENGTH + unpick) * 1000 });
    let said = -1;
    s.cloth.play(() => {
      const now = (clock.currentTime ?? (LENGTH + unpick) * 1000) / 1000;
      if (now < unpick) return LENGTH * (1 + Math.cos(Math.PI * now / unpick)) / 2;
      const t = Math.min(LENGTH, now - unpick), n = says.findLastIndex(([from]) => from <= t);
      if (n !== said) s.say(says[said = n][1]);
      // With reduced motion there is a picture for each sentence, and nothing moves in between.
      return still.matches ? [0, 4, LENGTH][n] : t;
    });
    await clock.finished;
    if (still.matches) return;
    // From here on it hangs in a light wind, until it is paused or woven again.
    s.say("One cloth. Pull at it: both sides hold.");
    s.again.hidden = false;
    await s.el.animate([{}, {}], { duration: 1000, iterations: Infinity }).finished;
  },

  async race(s) {
    s.on("shelf", "bad", false);
    s.set("shelf", "1 cup"); s.set("ann", "wants tea"); s.set("bob", "wants tea");
    s.say("One cup is left, and two customers want it.");
    await s.wait(1500);
    s.say("Both look at the shelf before either has paid.");
    await Promise.all([s.fly("ann", "shelf", "cups()"), s.fly("bob", "shelf", "cups()")]);
    s.say("Both see one cup.");
    await Promise.all([s.fly("shelf", "ann", "1"), s.fly("shelf", "bob", "1")]);
    s.set("ann", "pays"); s.set("bob", "pays");
    await s.wait(900);
    s.say("Ann takes the cup.");
    await s.fly("ann", "shelf", "takeCup()");
    s.set("shelf", "0 cups"); s.set("ann", "paid");
    await s.wait(800);
    s.say("Bob does too, still thinking of the one cup from before.");
    await s.fly("bob", "shelf", "takeCup()");
    s.set("bob", "paid"); s.on("shelf", "bad"); s.set("shelf", "-1 cups");
    s.say("Two cups sold, and there was one.");
  },

  // One error at a time goes up, through every function that has no case for it.
  async layers(s) {
    const { id, type, from, path } = s.choice ??= ERRORS[0];
    const mark = (n, name, yes = true) => s.on(`${id}-${n}`, name, yes);
    for (const c of s.el.querySelectorAll("i")) c.classList.remove("lit");
    for (const f of s.el.querySelectorAll(".floor")) f.classList.remove("here");
    s.el.classList.add("one");
    for (const [i, [floor, says]] of path.entries()) {
      const n = from + i;
      if (i) await s.fly(`${id}-${n - 1}`, `${id}-${n}`, type);
      s.on(path[Math.max(0, i - 1)][0], "here", false);
      s.on(floor, "here");
      mark(n, "lit");
      s.say(says);
      if (i < path.length - 1) await s.wait(2000);
    }
  },

  async restart(s) {
    s.on("clerk", "down", false);
    s.set("ann", "wants tea"); s.set("owner", "watching"); s.set("clerk", "serving");
    s.say("The clerk gets a message, and stumbles.");
    await s.wait(1200);
    s.set("clerk", "failed"); s.on("clerk", "down");
    await s.wait(700);
    s.say("The owner hears of it. Meanwhile Ann asks, and the message waits in the mailbox.");
    await Promise.all([s.fly("clerk", "owner", "Failed"), s.fly("ann", "clerk", "Buy")]);
    s.set("owner", "restarts"); s.set("clerk", "1 waiting");
    await s.wait(900);
    s.say("The owner starts the clerk again. The address and the mailbox are the same.");
    await s.fly("owner", "clerk", "restart");
    s.on("clerk", "down", false); s.set("clerk", "serving"); s.set("owner", "watching");
    await s.wait(900);
    s.say("The message that waited is handled.");
    await s.fly("clerk", "ann", "true");
    s.set("ann", "has tea");
    s.say("Ann has the tea, and never noticed the restart.");
  },

  async partition(s) {
    const links = cut => { s.get("ab").classList.toggle("cut", cut); s.get("ac").classList.toggle("cut", cut); };
    const lead = (id, yes) => s.on(id, "lead", yes);
    links(false); lead("a", true); lead("b", false);
    s.set("a", "leads"); s.set("b", "follows a"); s.set("c", "follows a");
    s.say("Node a leads, and every node agrees.");
    await s.wait(1800);
    links(true);
    s.say("The links to a are cut.");
    await s.wait(1600);
    s.set("b", "no leader"); s.set("c", "no leader");
    s.say("After some seconds, b and c take a for lost.");
    await s.wait(1600);
    await s.fly("b", "c", "I lead");
    lead("b", true); s.set("b", "leads"); s.set("c", "follows b");
    s.say("They elect b. But a still runs, so now there are two leaders.");
    await s.wait(2400);
    links(false);
    s.say("The links heal, and the two claims meet.");
    await s.wait(900);
    await s.fly("a", "b", "older claim");
    lead("b", false); s.set("b", "steps down");
    await s.wait(900);
    s.set("b", "follows a"); s.set("c", "follows a");
    s.say("The older claim wins. Exactly one leader is left.");
  },
};

const ERRORS = [
  { id: "sold", type: "OrderError", from: 0, name: "Jam is sold out", path: [
    ["total", "There is no price for jam. total fails with an OrderError."],
    ["available", "available has a case for it: it leaves out the jam and calls total again. The error ends here, and nobody above ever hears of it."],
  ] },
  { id: "file", type: "FileError", from: 0, name: "No price file", path: [
    ["total", "prices.json is not there. total fails with a FileError."],
    ["available", "available has no case for a FileError, so it is in its row and goes on up."],
    ["checkout", "checkout has none either."],
    ["reply", "reply has a case for a FileError. It writes the reason to the log, and the customer gets a 500."],
  ] },
  { id: "prices", type: "Invalid[Prices]", from: 0, name: "A broken price", path: [
    ["total", "A price is a text and no number. total fails with an Invalid[Prices]."],
    ["available", "available has no case for it, so it goes on up."],
    ["checkout", "checkout has none either. It has read an order, but this is not an Invalid[Order]."],
    ["reply", "reply has a case for an Invalid[Prices]. The mistake is ours, so the customer gets a 500, and nothing about our prices."],
  ] },
  { id: "order", type: "Invalid[Order]", from: 2, name: "A broken order", path: [
    ["checkout", "The order has no quantity. checkout fails with an Invalid[Order], before anything below was called."],
    ["reply", "reply has a case for an Invalid[Order]. The mistake is the customer's, who gets a 400 that says what to change."],
  ] },
];

/** Puts the cloth where its picture is, and draws when something has changed. Returns false where that cannot be done. */
function weaveCloth(s) {
  const canvas = document.createElement("canvas"), silk = cloth(canvas);
  if (!silk) return false;
  const picture = s.el.querySelector("img");
  let time = () => (still.matches ? LENGTH : 0), frame = 0, last = 0, phase = REST, shown = "", breeze = 0, seen = true, pull = 0, held = false;
  const hand = [0, 0, 0];   // where the pointer is, and how lively it was
  const WIND = 0.55, blows = () => s.el.getAnimations().some(a => a.playState === "running");
  if (!still.matches) phase -= WIND * LENGTH;   // so that the first weaving ends where the folds lie best
  // Slow frames can be the graphics card's fault, or the display's: a phone that saves power shows 30 a second. So fewer
  // pixels are tried once, and kept only if that helps.
  let times = [], before = 0, judged = false;
  const judge = ms => {
    if (judged || times.push(ms) < 30) return;
    const median = times.sort((a, b) => a - b)[15];
    times = [];
    if (before) { judged = true; if (median > before * 0.8) silk.share = 1; }
    else if (median > 26) { before = median; silk.share = 0.65; }
  };
  const draw = now => {
    if (s.lost) return;
    const dt = Math.min(0.05, (now - last) / 1000), t = time();
    judge(now - last);
    last = now;
    pull = held ? 1.8 : pull * Math.exp(-1.6 * dt);
    if (pull < 0.004) pull = 0;
    hand[2] = Math.abs(pull - hand[2]) < 0.004 ? pull : hand[2] + (pull - hand[2]) * (1 - Math.exp(-9 * dt));
    breeze += ((blows() ? WIND : 0) - breeze) * (1 - Math.exp(-1.2 * dt));
    if (breeze < 0.004) breeze = 0;
    phase += dt * (Math.min(1, hand[2]) + breeze);
    const key = [t, phase, ...hand, canvas.clientWidth, canvas.clientHeight].join();
    if (key !== shown) silk.draw(t, hand, phase);
    shown = key;
    const busy = seen && (pull || hand[2] || breeze || blows());
    frame = busy ? requestAnimationFrame(draw) : 0;
  };
  const wake = () => { if (!frame && !s.lost) { last = performance.now(); frame = requestAnimationFrame(draw); } };
  s.cloth = { play(clock) { time = clock; wake(); } };
  picture.replaceWith(canvas);
  new ResizeObserver(wake).observe(canvas);
  const about = s.caption.textContent;
  // Then the picture is all there is, with what it said at first.
  canvas.addEventListener("webglcontextlost", () => {
    s.lost = true;
    s.el.getAnimations().forEach(a => a.cancel());
    canvas.replaceWith(picture);
    s.button.hidden = s.again.hidden = true;
    s.say(about);
  });
  // The cloth gives way under the pointer, and comes to rest again.
  const feel = e => {
    if (still.matches) return;
    const r = canvas.getBoundingClientRect();
    hand[0] = (e.clientX - r.x - r.width / 2) / r.height;
    hand[1] = 0.5 - (e.clientY - r.y) / r.height;
    held = e.type === "pointerdown" || (held && e.type === "pointermove");
    pull = Math.max(pull, Math.min(1, pull + 0.06));
    wake();
  };
  s.el.addEventListener("pointermove", feel);
  s.el.addEventListener("pointerdown", feel);
  for (const end of ["pointerup", "pointercancel"]) addEventListener(end, () => { held = false; });
  // Nobody sees it move when it is scrolled away.
  new IntersectionObserver(([e]) => { seen = e.isIntersecting; if (seen) wake(); }).observe(s.el);
  s.again = Object.assign(document.createElement("button"), { type: "button", textContent: "Weave again", hidden: true });
  s.button.parentElement.append(s.again);
  s.wake = wake;
  if (!still.matches) s.say("The gold border is already locked into the maroon body.");
  return true;
}

for (const figure of document.querySelectorAll(".scene")) {
  const s = new Stage(figure), scene = scenes[figure.dataset.scene], { button } = s;
  if (figure.dataset.scene === "cloth" && !weaveCloth(s)) continue;
  let state = "ended";
  const running = () => s.el.getAnimations({ subtree: true });
  const label = { ended: "Replay", playing: "Pause", paused: "Play" };
  const become = next => { state = next; button.textContent = label[next]; };
  // Only the last call plays, once the scene that it cuts off has ended.
  let plays = 0;
  const play = () => {
    const mine = ++plays;
    running().forEach(a => a.cancel());
    setTimeout(() => {
      if (s.lost || mine !== plays) return;
      become("playing");
      scene(s).catch(() => {}).finally(() => become("ended"));
    });
  };
  button.hidden = false;
  s.again?.addEventListener("click", () => {
    s.again.hidden = true;
    button.focus({ preventScroll: true });
    play();
  });
  button.addEventListener("click", () => {
    if (state === "ended") play();
    else if (state === "playing") { running().forEach(a => a.pause()); become("paused"); }
    else { running().forEach(a => a.play()); become("playing"); s.wake?.(); }
  });
  if (figure.dataset.scene === "layers") {
    const choices = Object.assign(document.createElement("div"), { className: "choices" });
    choices.setAttribute("role", "group");
    choices.setAttribute("aria-label", "What goes wrong");
    s.caption.setAttribute("aria-live", "polite");
    const all = ERRORS.map(error => {
      const b = Object.assign(document.createElement("button"), { type: "button", textContent: error.name });
      b.addEventListener("click", () => {
        s.choice = error;
        all.forEach(o => o.setAttribute("aria-pressed", o === b));
        play();
      });
      b.setAttribute("aria-pressed", error === ERRORS[0]);
      return b;
    });
    choices.append(...all);
    s.el.after(choices);
  }
  if (still.matches || s.cloth) button.textContent = "Play";
  if (!still.matches) {
    const seen = new IntersectionObserver(([e]) => {
      if (!e.isIntersecting) return;
      seen.disconnect();
      if (!plays) play();   // or somebody has started it already
    }, { threshold: 0.7 });
    seen.observe(s.el);
  }
}

// An effect travels along its thread to what handles it: once for each thread as the page opens, then when pointed at.
const weave = document.querySelector(".weave");
if (weave && !still.matches) {
  const travel = row => {
    const cells = [...row.querySelectorAll(".performs, .handles")];
    if (cells.length < 2 || row.querySelector(".bead")) return;
    const bead = Object.assign(document.createElement("i"), { className: "bead" });
    bead.setAttribute("aria-hidden", "true");
    cells[0].append(bead);
    const far = cells.at(-1).offsetLeft - cells[0].offsetLeft;
    bead.animate([{ transform: "translateX(0)" }, { transform: `translateX(${far}px)` }], { duration: 260 * (cells.length - 1) + 300, easing: "cubic-bezier(0.65, 0, 0.35, 1)" })
      .finished.finally(() => bead.remove());
  };
  const rows = [...weave.querySelectorAll("tbody tr")];
  rows.forEach((row, i) => {
    row.addEventListener("pointerenter", () => travel(row));
    setTimeout(() => travel(row), 2300 + i * 220);
  });
}
