'use strict';

const HEALTH_MS = 20000;
const POOL_MS = 5000;
const HISTORY_MS = 15 * 60 * 1000;
const TILES = [
  ['host_cpu_busy_percent', 'CPU busy', '%'],
  ['load_per_core', 'Load / core', ''],
  ['memory_available_percent', 'Memory free', '%'],
  ['memory_pressure_level', 'Memory pressure', ''],
  ['swap_used_gb', 'Swap', ' GB'],
  ['simulators_memory_gb', 'Simulators memory', ' GB'],
  ['simulator_memory_gb_each', 'Per simulator', ' GB'],
  ['disk_free:simulators', 'Disk free', '%'],
];

const state = { pool: null, simulators: [], history: [], simTimer: null, simGeneration: 0, dialogMode: null };
const $ = (id) => document.getElementById(id);

function el(tag, attrs = {}, text) {
  const node = document.createElement(tag);
  Object.entries(attrs).forEach(([k, v]) => node.setAttribute(k, v));
  if (text !== undefined) node.textContent = text;
  return node;
}

function showError(message) {
  $('error').textContent = message;
  $('error').classList.toggle('hidden', !message);
}

async function api(url, options = {}) {
  const response = await fetch(url, options);
  const text = await response.text();
  const body = text ? JSON.parse(text) : null;
  if (!response.ok) throw new Error((body && (body.error?.message || body.message)) || `${response.status} ${url}`);
  return body;
}

async function act(label, url, options) {
  try {
    await api(url, options);
    showError('');
  } catch (e) {
    showError(`${label} failed: ${e.message}`);
  }
  loadPool();
  loadSimulators();
}

// region: health
async function loadHealth() {
  try {
    const report = await api('/status/health');
    const checks = Object.fromEntries(report.checks.map((c) => [c.name, c]));
    renderTiles(checks);
    const build = checks.build?.value ?? '';
    const uptime = checks.uptime_seconds?.value;
    $('build').textContent = `${build}${uptime ? ' · up ' + formatDuration(uptime * 1000) : ''}`;
    const cpu = checks.host_cpu_busy_percent?.value;
    const free = checks.memory_available_percent?.value;
    if (typeof cpu === 'number' && typeof free === 'number') {
      const now = Date.now();
      state.history.push({ t: now, cpu, mem: 100 - free });
      state.history = state.history.filter((p) => now - p.t <= HISTORY_MS);
      renderChart();
    }
  } catch (e) {
    showError(`Health: ${e.message}`);
  }
}

function renderTiles(checks) {
  const tiles = $('resources');
  tiles.replaceChildren(...TILES.filter(([name]) => checks[name]).map(([name, label, unit]) => {
    const check = checks[name];
    const tile = el('div', { class: `tile ${check.status}`, title: check.message });
    tile.append(el('div', { class: 'label' }, label));
    const value = name === 'memory_pressure_level' ? check.message.replace('memory pressure ', '') : `${round(check.value)}${unit}`;
    tile.append(el('div', { class: 'value' }, value));
    return tile;
  }));
}

function renderChart() {
  const svg = $('chart');
  const now = Date.now();
  const line = (key, color) => {
    const points = state.history.map((p) => `${(600 * (1 - (now - p.t) / HISTORY_MS)).toFixed(1)},${(78 - 0.76 * p[key]).toFixed(1)}`);
    const poly = document.createElementNS('http://www.w3.org/2000/svg', 'polyline');
    poly.setAttribute('points', points.join(' '));
    poly.setAttribute('fill', 'none');
    poly.setAttribute('stroke', color);
    poly.setAttribute('stroke-width', '1.5');
    return poly;
  };
  svg.replaceChildren(line('cpu', '#378add'), line('mem', '#1d9e75'));
}
// endregion

// region: pool
async function loadPool() {
  try {
    state.pool = await api('/pool');
  } catch (e) {
    state.pool = null;
  }
  renderPool();
}

function renderPool() {
  const pool = state.pool;
  const poolState = pool ? pool.state : 'off';
  $('pool-state').textContent = poolState;
  $('pool-state').className = `badge ${poolState}`;
  $('pool-spec').textContent = pool && pool.spec
    ? `${pool.spec.model} · ${pool.spec.os} · size ${pool.limit} · use_wda ${pool.spec.use_wda} · ready ${pool.ready} · warming ${pool.warming} · leased ${pool.leased} · failures ${pool.failures}${pool.last_error ? ' · ' + pool.last_error : ''}`
    : 'Pool is off';
  const inPool = poolState === 'pool';
  $('restart-all').classList.toggle('hidden', !inPool);
  $('drain').classList.toggle('hidden', !inPool);
  $('enable').classList.toggle('hidden', poolState !== 'on_demand' && poolState !== 'off');
  renderSimulators();
}

function openSpecDialog(mode) {
  state.dialogMode = mode;
  const spec = state.pool?.spec;
  $('spec-title').textContent = mode === 'restart' ? 'Restart all simulators' : 'Enable pool';
  $('spec-ok').textContent = mode === 'restart' ? 'Restart' : 'Enable';
  $('spec-model').value = spec?.model ?? '';
  $('spec-os').value = spec?.os ?? '';
  $('spec-wda').checked = spec?.use_wda ?? false;
  const leased = state.pool?.leased ?? 0;
  $('spec-warning').textContent = mode === 'restart' && leased > 0 ? `${leased} lease(s) will be ended.` : '';
  // returnValue survives between openings, and Esc does not reset it
  $('spec-dialog').returnValue = '';
  $('spec-dialog').showModal();
}

function submitSpecDialog() {
  const wanted = { model: $('spec-model').value.trim(), os: $('spec-os').value.trim(), use_wda: $('spec-wda').checked };
  const json = { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(wanted) };
  if (state.dialogMode === 'enable') return act('Enable pool', '/pool', json);
  const current = state.pool?.spec;
  const unchanged = current && current.model === wanted.model && current.os === wanted.os && current.use_wda === wanted.use_wda;
  if (unchanged) return act('Restart all', '/pool/recycle', { method: 'POST' });
  // Keep the other settings, such as the lease timeout; the server derives the profile from use_wda
  const spec = { ...current, ...wanted, profile: undefined };
  return act('Restart all', '/pool/recycle', { ...json, body: JSON.stringify(spec) });
}
// endregion

// region: simulators
async function loadSimulators() {
  try {
    const data = await api(`api/simulators?interval=${$('interval').value}`);
    state.simulators = data.simulators;
    renderSimulators();
  } catch (e) {
    showError(`Simulators: ${e.message}`);
  }
}

function renderSimulators() {
  const sims = state.simulators;
  const count = (status) => sims.filter((s) => s.status === status).length;
  $('counts').textContent = `Simulators: ${sims.length} (ready ${count('ready')}, warming ${count('warming')}, leased ${count('leased')}, unmanaged ${count('unmanaged')})`;
  const asTable = $('as-table').checked;
  $('grid').classList.toggle('hidden', asTable);
  $('table').classList.toggle('hidden', !asTable);
  if (asTable) renderTable(sims); else renderGrid(sims);
}

function renderGrid(sims) {
  const grid = $('grid');
  const existing = new Map([...grid.children].map((card) => [card.dataset.udid, card]));
  const cards = sims.map((sim) => {
    const card = existing.get(sim.udid) || newCard(sim.udid);
    fillCard(card, sim);
    if (sim.booted) refreshThumbnail(card.querySelector('img'), sim.udid);
    return card;
  });
  grid.replaceChildren(...cards);
}

function newCard(udid) {
  const card = el('div', { class: 'card' });
  card.dataset.udid = udid;
  const img = el('img', { class: 'shot', alt: `Screen of ${udid}` });
  img.addEventListener('click', () => window.open(`api/simulators/${udid}/screenshot.jpg`, '_blank'));
  card.append(img, el('div', { class: 'row status' }), el('div', { class: 'row muted info' }));
  return card;
}

function fillCard(card, sim) {
  card.className = `card ${sim.kind}`;
  const status = card.querySelector('.status');
  status.replaceChildren(el('span', { class: `badge ${sim.status}` }, sim.status), el('span', { class: 'muted' }, sim.memory_gb != null ? `${round(sim.memory_gb)} GB` : ''));
  const lease = sim.leased_since ? ` · ${formatDuration(Date.now() - Date.parse(sim.leased_since))}` : '';
  card.querySelector('.info').textContent = `${sim.booted ? sim.name : 'booting'} · ${sim.udid.slice(0, 8)}${lease}`;
  card.title = `${sim.udid} ${sim.os}${sim.ref ? ' · lease ' + sim.ref : ''}`;
  let button = card.querySelector('button');
  const canRestart = sim.kind === 'pool' && state.pool?.state === 'pool';
  if (canRestart && !button) {
    button = el('button', { type: 'button' }, 'Restart');
    button.addEventListener('click', () => restartOne(card.dataset.udid));
    card.append(button);
  } else if (!canRestart && button) {
    button.remove();
  }
}

// Swaps the image only after the new frame loaded, so the card does not flash
function refreshThumbnail(img, udid) {
  const next = new Image();
  next.onload = () => { img.src = next.src; };
  next.src = `api/simulators/${udid}/thumb.jpg?t=${Date.now()}`;
}

function renderTable(sims) {
  const rows = sims.map((sim) => {
    const tr = el('tr');
    const lease = sim.ref ? `${sim.ref} · ${formatDuration(Date.now() - Date.parse(sim.leased_since))}` : '';
    [sim.udid, sim.name, sim.os, sim.status, lease, sim.memory_gb != null ? `${round(sim.memory_gb)} GB` : ''].forEach((v) => tr.append(el('td', {}, v)));
    const td = el('td');
    if (sim.kind === 'pool' && state.pool?.state === 'pool') {
      const button = el('button', { type: 'button' }, 'Restart');
      button.addEventListener('click', () => restartOne(sim.udid));
      td.append(button);
    }
    tr.append(td);
    return tr;
  });
  $('table').querySelector('tbody').replaceChildren(...rows);
}

function restartOne(udid) {
  const sim = state.simulators.find((s) => s.udid === udid);
  const note = sim?.status === 'leased' ? ' Its lease will end.' : '';
  if (!confirm(`Restart simulator ${udid}?${note}`)) return;
  act('Restart', `/pool/clones/${encodeURIComponent(udid)}/recycle`, { method: 'POST' });
}

// Next poll starts after the previous answer, so a slow server never gets a queue of requests
// A new loop (interval change) supersedes the running one, which stops at its next turn
async function pollSimulators() {
  const generation = ++state.simGeneration;
  clearTimeout(state.simTimer);
  await loadSimulators();
  if (generation !== state.simGeneration) return;
  state.simTimer = setTimeout(pollSimulators, Number($('interval').value) * 1000);
}

async function pollEvery(load, ms) {
  await load();
  setTimeout(() => pollEvery(load, ms), ms);
}
// endregion

function round(value) {
  return typeof value === 'number' ? Math.round(value * 10) / 10 : value;
}

function formatDuration(ms) {
  const minutes = Math.floor(ms / 60000);
  if (minutes < 60) return `${minutes} min`;
  const hours = Math.floor(minutes / 60);
  return hours < 24 ? `${hours} h ${minutes % 60} min` : `${Math.floor(hours / 24)} d ${hours % 24} h`;
}

$('host').textContent = location.hostname;
document.title = `${location.hostname}: device server`;
$('restart-all').addEventListener('click', () => openSpecDialog('restart'));
$('enable').addEventListener('click', () => openSpecDialog('enable'));
$('drain').addEventListener('click', () => {
  if (confirm('Drain the pool? Free simulators are deleted; leased ones stay until released.')) act('Drain', '/pool', { method: 'DELETE' });
});
$('spec-dialog').addEventListener('close', () => {
  if ($('spec-dialog').returnValue === 'ok') submitSpecDialog();
});
$('interval').addEventListener('change', pollSimulators);
$('as-table').addEventListener('change', renderSimulators);

pollEvery(loadHealth, HEALTH_MS);
pollEvery(loadPool, POOL_MS);
pollSimulators();
