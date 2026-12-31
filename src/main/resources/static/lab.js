'use strict';
const $ = id => document.getElementById(id);
const format = n => n.toLocaleString('en-US');
let key, command, pending = false, count = 0, entries = [], accounts = [], cycle = 0;
const fields = ['from', 'to', 'amount'];

function reset() {
  const bytes = crypto.getRandomValues(new Uint8Array(6));
  key = 'desk-' + Array.from(bytes, v => v.toString(16).padStart(2, '0')).join('');
  $('key').textContent = key;
  command = null;
  entries = [];
  $('receipt-id').textContent = 'Each new key records one outcome.';
  $('status').textContent = 'Awaiting request';
  $('status').className = '';
  $('message').textContent = 'Choose “Race 8 copies” to send eight requests at the same time.';
  counters();
  buttons();
}

function buttons() {
  for (const id of fields) $(id).disabled = pending || !!command;
  for (const id of ['send', 'race']) $(id).disabled = pending || !accounts.length || !!command;
  $('retry').disabled = pending || !command;
  $('change').disabled = pending || !entries.some(e => e.id);
  $('fresh').disabled = pending || !accounts.length;
}

function counters() {
  $('tries').textContent = entries.length;
  $('originals').textContent = entries.filter(e => e.kind === 'Recorded' || e.kind === 'Declined').length;
  $('replays').textContent = entries.filter(e => e.kind === 'Replay').length;
  $('conflicts').textContent = entries.filter(e => e.kind === 'Conflict').length;
}

function renderAccounts() {
  $('accounts').replaceChildren();
  for (const field of ['from', 'to']) {
    const account = accounts.find(a => a.id === +$(field).value);
    if (!account) continue;
    const div = document.createElement('div');
    div.className = 'account';
    const name = document.createElement('strong');
    name.textContent = 'Account ' + account.id;
    const opening = document.createElement('em');
    opening.textContent = 'Opening ' + format(account.openingCents);
    const balance = document.createElement('span');
    balance.textContent = format(account.balanceCents) + ' ¢';
    div.append(name, opening, balance);
    $('accounts').append(div);
  }
}

async function get(path) {
  const res = await fetch('/v1/' + path, {cache: 'no-store'});
  if (!res.ok) throw new Error('GET ' + path + ' returned ' + res.status);
  return res.json();
}

async function refresh(attempt = 0) {
  const generation = ++cycle;
  try {
    const [rows, audit] = await Promise.all([get('accounts'), get('audit')]);
    if (generation !== cycle) return;
    if (!accounts.length) {
      for (const el of [$('from'), $('to')]) {
        for (const a of rows) el.add(new Option('Account ' + a.id, String(a.id)));
      }
      $('to').value = '2';
    }
    accounts = rows;
    renderAccounts();
    $('total').textContent = format(audit.balanceCents);
    $('posted').textContent = format(audit.posted);
    $('consumed').textContent = format(audit.consumed);
    $('pending').textContent = format(audit.unacknowledged);
    $('errors').textContent = format(audit.balanceErrors + audit.projectionErrors +
      audit.bundleErrors + audit.deliveryErrors);
    $('health').textContent = !audit.healthy ? 'Audit failed' : audit.converged ? 'Reconciled' : 'Relay behind';
    $('health').className = 'state ' + (!audit.healthy ? 'fail' : audit.converged ? 'ok' : 'wait');
    if (audit.healthy && !audit.converged && attempt < 10) {
      setTimeout(() => { if (generation === cycle) refresh(attempt + 1); }, 500);
    }
  } catch (error) {
    $('health').className = 'state fail';
    $('health').textContent = 'Unavailable';
    $('message').textContent = 'Could not read the ledger. Check the database and refresh.';
  } finally {
    buttons();
  }
}

async function request(payload) {
  const n = ++count;
  const before = performance.now();
  let code = '—', kind = 'Unknown', color = 'wait', id, reason;
  try {
    const response = await fetch('/v1/transfers', {
      method:'POST',
      headers:{'Idempotency-Key':key, 'Content-Type':'application/json'},
      body:JSON.stringify(payload)
    });
    code = response.status;
    const body = await response.json();
    id = body.id;
    reason = body.reason;
    if (code === 409) { kind = 'Conflict'; color = 'fail'; }
    else if (response.headers.get('Idempotency-Replayed') === 'true') { kind = 'Replay'; color = 'blue'; }
    else if (code === 201) { kind = 'Recorded'; color = 'ok'; }
    else if (code === 422) { kind = 'Declined'; color = 'wait'; }
    else if (code === 400) { kind = 'Invalid'; color = 'fail'; }
  } catch {
    // Transport failure does not imply rollback. Keep the key for a retry.
  }
  const ms = (performance.now() - before).toFixed(1);
  $('hint').hidden = true;
  const log = $('history');
  const row = log.insertRow(0);
  for (const v of ['#' + n, key, format(payload.amountCents), code]) row.insertCell().textContent = v;
  const chip = document.createElement('span');
  chip.className = 'result ' + color;
  chip.textContent = kind;
  row.insertCell().append(chip);
  row.insertCell().textContent = id ? id.slice(0, 13) + '…' : '—';
  row.insertCell().textContent = ms;
  if (log.rows.length > 40) log.deleteRow(40);
  entries.push({id, kind, reason});
  counters();
}

async function submit(times, change = 0) {
  if (pending) return;
  if (!command) {
    const fromAccount = +$('from').value, toAccount = +$('to').value;
    const amountCents = $('amount').valueAsNumber;
    if (fromAccount === toAccount || !Number.isSafeInteger(amountCents) || amountCents < 1 || amountCents > 1e9) {
      $('message').textContent = 'Choose distinct accounts and enter 1 to 1,000,000,000 whole cents.';
      return;
    }
    command = {fromAccount, toAccount, amountCents};
  }
  pending = true;
  buttons();
  try {
    const payload = {...command, amountCents: command.amountCents + change};
    await Promise.all(Array.from({length:times}, () => request(payload)));
    const confirmed = entries.find(e => e.id);
    const conflict = entries.some(e => e.kind === 'Conflict');
    const multiple = new Set(entries.filter(e => e.id).map(e => e.id)).size > 1;
    const unknown = entries.some(e => e.kind === 'Unknown');
    $('receipt-id').textContent = confirmed ? confirmed.id : 'No confirmed receipt';
    $('status').textContent = multiple ? 'Inconsistent' : !confirmed ? 'Unconfirmed' :
      confirmed.reason ? 'Rejected' : 'Posted';
    $('status').className = multiple ? 'fail' : !confirmed || confirmed.reason ? 'wait' : 'ok';
    $('message').textContent = multiple ? 'Different receipt IDs returned for this key. Inspect the request history.' :
      !confirmed ? 'Outcome unknown. Repeat the same request before using a new key.' :
      conflict ? 'The changed amount was refused with HTTP 409. The original receipt is unchanged.' :
      confirmed.reason ? 'The rejection is recorded (' + confirmed.reason + '). Retrying returns the same decision.' :
      unknown ? 'At least one response was lost. Compare the confirmed receipt ID with a retry.' :
      entries.length > 1 ? 'All successful attempts reference one transfer. Only one debit and one credit were recorded.' :
      'Transfer committed. Repeat it or try a different amount with this key.';
    await refresh();
  } finally {
    pending = false;
    buttons();
  }
}

$('from').onchange = $('to').onchange = renderAccounts;
$('send').onclick = () => submit(1);
$('race').onclick = () => submit(8);
$('retry').onclick = () => submit(1);
$('change').onclick = () => submit(1, 1);
$('fresh').onclick = reset;
$('refresh').onclick = () => refresh();
reset();
refresh();
