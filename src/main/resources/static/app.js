const $ = (s) => document.querySelector(s);
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

async function api(path, body) {
  const res = await fetch("/api/sim" + path, {
    method: body === undefined ? "GET" : "POST",
    headers: body ? { "Content-Type": "application/json" } : {},
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!res.ok) throw new Error(await res.text());
  return res.json();
}

const TYPES = {
  stripe: ["customer.subscription.created", "customer.subscription.updated", "customer.subscription.deleted", "invoice.paid"],
  revenuecat: ["INITIAL_PURCHASE", "RENEWAL", "CANCELLATION", "UNCANCELLATION", "EXPIRATION", "PRODUCT_CHANGE", "BILLING_ISSUE", "TRANSFER"],
};
const SOURCE = { stripe: ["Stripe · web", "$"], apple: ["App Store · iOS", ""], google: ["Google Play · Android", "▶"] };
const OUTCOME = { APPLIED: "good", REPEATED: "info", IGNORED: "", FLAGGED: "bad", REJECTED: "bad", ERROR: "warn" };

let provider = "stripe";
let lastState = null;

function setProvider(p) {
  provider = p;
  document.querySelectorAll("#provider button").forEach((b) => b.classList.toggle("active", b.dataset.v === p));
  $("#type").innerHTML = TYPES[p].map((t) => `<option>${t}</option>`).join("");
  $("#storeWrap").hidden = p !== "revenuecat";
  $("#sandboxWrap").hidden = p !== "revenuecat";
  $("#capeWrap").hidden = p !== "stripe";
}

function render(s) {
  lastState = s;
  const sub = s.subscription;
  const src = sub ? (sub.source || "stripe") : null;
  const [srcLabel, icon] = src ? SOURCE[src] : ["No subscription", "–"];
  const statusCls = sub?.status === "active" ? "good" : sub?.status === "cancelled" ? "warn" : "";
  $("#entitlement").innerHTML = `
    <div class="ent-head fade-up"><div class="ent-icon ${src || "none"}">${icon}</div>
      <div><b>${s.paid ? "Paid reader" : "Free reader"}</b>
        <span class="badge ${s.paid ? "good" : ""}">${s.paid ? "isPaid() = true" : "isPaid() = false"}</span>
        ${sub ? `<span class="badge ${statusCls}">${esc(sub.status)}</span>` : ""}</div></div>
    ${sub ? `<dl class="kv">
      <dt>Bought through</dt><dd>${esc(srcLabel)}</dd>
      <dt>Plan</dt><dd>${esc(sub.subscriptionType)}</dd>
      <dt>Paid until</dt><dd>${esc(sub.subscriptionUntil ?? "–")}</dd>
      <dt>Subscription id</dt><dd>${esc(sub.subscriptionId ?? "–")}</dd>
      <dt>Last event at</dt><dd>${sub.lastEventTimestampMs ? new Date(sub.lastEventTimestampMs).toISOString().replace(".000", "") : "–"}</dd>
    </dl>` : `<div class="empty">No subscription record yet. Run a scenario or send an event.</div>`}
    <div class="guard"><b>Can this user start another purchase?</b><br>${s.guard.allowed
      ? `<span style="color:var(--good)">Yes: checkout allowed</span>`
      : `<span style="color:var(--bad)">No: 409 Conflict</span> · ${esc(s.guard.reason)}`}</div>
    ${s.flags.map((f) => `<div class="flag fade-up"><b>⚑ Admin flag: ${esc(f.type)}</b>
      <span>${esc(Object.entries(f).filter(([k]) => !["type", "raisedAt"].includes(k)).map(([k, v]) => `${k}=${v}`).join("  "))}</span></div>`).join("")}`;

  $("#processed").textContent = `· ${s.processedEvents} unique events processed`;
  const ds = [...s.deliveries].reverse();
  $("#log").innerHTML = ds.length
    ? `<div class="log">${ds.map((d, i) => `<div class="ev fade-up" style="animation-delay:${i * 50}ms">
        <span class="n">#${d.seq}</span>
        <span class="prov ${d.provider}">${d.provider === "stripe" ? "Stripe" : "RevenueCat"}</span>
        <div class="main"><code>${esc(d.eventType ?? "?")}</code> <span class="faint mono" style="font-size:11.5px">${esc((d.eventId ?? "").slice(0, 18))}</span>
          ${d.note ? `<div class="note">${esc(d.note)}</div>` : ""}<div class="reason">${esc(d.reason)}</div></div>
        <div class="res"><span class="http">${d.httpStatus}</span><span class="badge ${OUTCOME[d.outcome] ?? ""}">${d.outcome}</span></div>
      </div>`).join("")}</div>`
    : `<div class="empty">No webhooks received yet.</div>`;
}

async function runScenario(id, btn) {
  document.querySelectorAll(".scn").forEach((b) => b.classList.toggle("active", b === btn));
  render(await api("/scenario/" + id, {}));
}

async function send(extra = {}) {
  render(await api("/send", {
    provider, type: $("#type").value, store: $("#store").value, plan: $("#plan").value,
    ageMinutes: Number($("#age").value) || 0, tamper: $("#tamper").checked, cancelAtPeriodEnd: $("#cape").checked,
    sandbox: $("#sandbox").checked, ...extra,
  }));
}

async function redeliver() {
  const last = lastState?.deliveries?.[0];
  if (!last?.eventId) return;
  setProvider(last.provider);
  if (TYPES[last.provider].includes(last.eventType)) $("#type").value = last.eventType;
  await send({ eventId: last.eventId, tamper: false });
}

async function race() {
  const pods = Number($("#pods").value), useLock = $("#useLock").checked;
  const r = await fetch(`/api/sim/race?pods=${pods}&useLock=${useLock}`, { method: "POST" }).then((x) => x.json());
  const ok = r.sends === 1;
  $("#race").innerHTML = `<p class="race-sum fade-up">${pods} pods fired <code>${esc(r.lockKey)}</code> at the same instant →
      <b class="${ok ? "good" : "bad"}">${r.sends} digest email${r.sends === 1 ? "" : "s"} sent</b> to each user${ok ? "" : ". Every reader gets duplicates."}</p>
    <div class="pods">${r.pods.map((p, i) => `<div class="pod ${useLock ? (p.won ? "won" : "skip") : "sent"} fade-up" style="animation-delay:${i * 20}ms">
      <div class="nm">${esc(p.name)}</div><div class="st">${useLock ? (p.won ? "✓ claimed · sent" : "skipped") : "sent"}</div></div>`).join("")}</div>`;
}

async function init() {
  const scenarios = await api("/scenarios");
  $("#scenarios").innerHTML = scenarios.map((s) => `<button class="scn" data-id="${s.id}"><b>${esc(s.title)}</b><span>${esc(s.description)}</span></button>`).join("");
  document.querySelectorAll(".scn").forEach((b) => (b.onclick = () => runScenario(b.dataset.id, b)));
  document.querySelectorAll("#provider button").forEach((b) => (b.onclick = () => setProvider(b.dataset.v)));
  setProvider("stripe");
  $("#sendBtn").onclick = () => send();
  $("#redeliverBtn").onclick = redeliver;
  $("#resetBtn").onclick = async () => { document.querySelectorAll(".scn").forEach((b) => b.classList.remove("active")); render(await api("/reset", {})); $("#race").innerHTML = ""; };
  $("#pods").oninput = () => ($("#podsVal").textContent = $("#pods").value);
  $("#raceBtn").onclick = race;
  await runScenario("paid-twice", document.querySelector('.scn[data-id="paid-twice"]'));
  race();
}

init();
