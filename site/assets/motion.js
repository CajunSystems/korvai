// The scenes on the front page. Without this file, or with reduced motion, each shows how it ends, with the whole
// story below it. A scene plays once when it comes into view, and can be paused and replayed.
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
  async race(s) {
    s.on("cell", "bad", false);
    s.set("cell", "0"); s.set("f1", "adds 1"); s.set("f2", "adds 1");
    s.say("Two fibers each want to add 1 to the cell.");
    await s.wait(1500);
    s.say("Both ask for its value before either has written.");
    await Promise.all([s.fly("f1", "cell", "Read"), s.fly("f2", "cell", "Read")]);
    s.say("Both are told 0.");
    await Promise.all([s.fly("cell", "f1", "0"), s.fly("cell", "f2", "0")]);
    s.set("f1", "has 0"); s.set("f2", "has 0");
    await s.wait(700);
    s.say("Fiber 1 writes 0 + 1.");
    await s.fly("f1", "cell", "Write 1");
    s.set("cell", "1"); s.set("f1", "done");
    await s.wait(800);
    s.say("Fiber 2 does the same, from the old value.");
    await s.fly("f2", "cell", "Write 1");
    s.set("f2", "done"); s.on("cell", "bad"); s.set("cell", "1, not 2");
    s.say("Two increments, and the cell says 1. One was lost.");
  },

  async restart(s) {
    s.on("counter", "down", false);
    s.set("app", "sends"); s.set("sup", "watching"); s.set("counter", "n = 0");
    s.say("The app sends Inc(5).");
    await s.fly("app", "counter", "Inc(5)");
    s.set("counter", "n = 5");
    await s.wait(700);
    s.say("A negative increment makes the counter fail.");
    await s.fly("app", "counter", "Inc(-1)");
    s.set("counter", "failed"); s.on("counter", "down");
    await s.wait(700);
    s.say("The supervisor hears of it. Meanwhile Inc(2) arrives, and waits in the mailbox.");
    await Promise.all([s.fly("counter", "sup", "Failed"), s.fly("app", "counter", "Inc(2)")]);
    s.set("sup", "restarts"); s.set("counter", "1 waiting");
    await s.wait(900);
    s.say("It starts the counter again from 0. The address and the mailbox are the same.");
    await s.fly("sup", "counter", "restart");
    s.on("counter", "down", false); s.set("counter", "n = 0"); s.set("sup", "watching");
    await s.wait(900);
    s.set("counter", "n = 2");
    s.say("The message that waited is handled.");
    await s.wait(900);
    s.set("app", "asks");
    await s.fly("app", "counter", "Get");
    await s.fly("counter", "app", "2");
    s.set("app", "got 2");
    s.say("The answer is 2. The app never noticed the restart.");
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

for (const figure of document.querySelectorAll(".scene")) {
  const s = new Stage(figure), scene = scenes[figure.dataset.scene], { button } = s;
  let state = "ended";
  const running = () => s.el.getAnimations({ subtree: true });
  const label = { ended: "Replay", playing: "Pause", paused: "Play" };
  const become = next => { state = next; button.textContent = label[next]; };
  const play = () => {
    become("playing");
    scene(s).catch(() => {}).finally(() => become("ended"));
  };
  button.hidden = false;
  button.addEventListener("click", () => {
    if (state === "ended") play();
    else if (state === "playing") { running().forEach(a => a.pause()); become("paused"); }
    else { running().forEach(a => a.play()); become("playing"); }
  });
  if (still.matches) button.textContent = "Play";
  else {
    const seen = new IntersectionObserver(([e]) => {
      if (e.isIntersecting) { seen.disconnect(); play(); }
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
