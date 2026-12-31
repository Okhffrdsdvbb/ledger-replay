'use strict';
const $ = id => document.getElementById(id);
const {rounds, totals} = JSON.parse($('evidence').textContent);
const letter = i => String.fromCharCode(65 + i);
const fmt = n => n.toLocaleString('en-US');
const ms = v => (v / 1e6).toFixed(2);
const bit = i => 1 << i;
const first = bits => 31 - Math.clz32(bits & -bits);
const label = v => String(v).padStart(2, '0');
const set = (id, text) => { $(id).textContent = text; };
function el(tag, cls, text) {
  const node = document.createElement(tag);
  node.className = cls;
  if (text !== undefined) node.textContent = text;
  return node;
}
let zh = navigator.language.toLowerCase().startsWith('zh');
let index = 0, h = rounds[0], changed = false, path = [], selected = 0;
const t = (en, cn) => zh ? cn : en;
const mask = () => path.reduce((m, i) => m | bit(i), 0);
const state = () => changed ? [0, 0, 0] : h.states[mask()];
const describe = c => ({
  posted: t('Posted', '入账'), rejected: t('Rejected', '拒绝'),
  replay: t('Replay', '重放'), conflict: t('Conflict', '冲突')
})[c.kind];

function labels() {
  document.documentElement.lang = zh ? 'zh-CN' : 'en';
  const text = {
    language:t('中文','English'), edition:t('History explorer','并发回放'),
    offline:t('Offline · Recorded HTTP calls','离线 · 实录请求'),
    heading:t('Which call can go first?', '这些请求可以按什么顺序执行？'),
    subtitle:t(fmt(totals.calls) + ' HTTP calls across ' + totals.histories + ' histories. Pick a row to examine your next move.',
               totals.histories + ' 轮实验，共 ' + fmt(totals.calls) + ' 次 HTTP 调用。点击请求，检查它能否排在下一位。'),
    history:t('Request intervals','请求时间线'), real:t('Recorded','原始记录'),
    fault:t('Move original last','让原请求最后执行'), req:t('Call','请求'),
    money:t('Transfer · cents','转账 · 分'), result:t('Response','响应'),
    orders:t('Possible orders','剩余合法顺序'), undo:t('Undo','撤回'),
    next:t('Next','下一步'), finish:t('Finish','完成'), balances:t('Account balances','账户余额'),
    unit:t('cents','分'), learn:t('Model and experiments ↗','原理与实验 ↗'),
    scope:t('Each bar runs from invocation to response. A blue letter marks a legal next call. Counts are precomputed for one batch of simulated transfers. A valid order is one explanation of the evidence. The actual commit order is unknown.',
            '横条从请求发出延伸到响应收到，蓝底字母表示可选的下一步。所有顺序都由检查器对单轮模拟转账预先计算。合法顺序是一种可能的解释，真实提交顺序未知。')
  };
  for (const [id, value] of Object.entries(text)) set(id, value);
  $('round').replaceChildren(...rounds.map((_, i) => {
    const option = el('option', '', t('History ', '第 ') + label(i+1) + t(' / ', ' 轮 / ') + rounds.length);
    option.value = i;
    return option;
  }));
  $('round').value = index;
  for (const [id, value] of [['previous',t('Previous history','上一轮')],['forward',t('Next history','下一轮')],['round',t('History','轮次')]]) {
    $(id).setAttribute('aria-label',value);
  }
}

function balances(order) {
  const current = {...h.before};
  for (const i of order) {
    const c = h.calls[i];
    if (c.kind !== 'posted') continue;
    const [a,b,n] = c.cmd;
    current[a] -= n; current[b] += n;
  }
  return current;
}

function deadReason(i) {
  const then = balances([...path, i]), done = mask() | bit(i);
  for (const [j, c] of h.calls.entries()) {
    if (done & bit(j) || c.kind !== 'rejected' || c.reason !== 'INSUFFICIENT_FUNDS') continue;
    const a = c.cmd[0];
    const spend = h.calls.reduce((sum, x, k) => sum +
      (!(done & bit(k)) && x.kind === 'posted' && x.cmd[0] === a ? x.cmd[2] : 0), 0);
    const lower = then[a] - spend;
    if (lower >= c.cmd[2]) {
      return t('Dead end. Even after all remaining debits, account ' + a + ' would have at least ' + fmt(lower) + ' cents. Call ' + letter(j) + ' could no longer be declined for ' + fmt(c.cmd[2]) + '.',
               '这一步单独看合法，但之后即使扣除所有剩余支出，账户 ' + a + ' 也至少有 ' + fmt(lower) + ' 分。无法解释 ' + letter(j) + ' 支出 ' + fmt(c.cmd[2]) + ' 分时为何余额不足。');
    }
  }
  return t('This call is legal on its own. No remaining order can explain all receipts and final balances.',
           '该请求单独看合法，但之后没有任何顺序能同时解释剩余回执和最终余额。');
}

function reason(i) {
  const m = mask(), call = h.calls[i], [a,b,n] = call.cmd;
  const key = 'K' + call.key;
  const original = h.calls.findIndex(c => c.key === call.key && ['posted','rejected'].includes(c.kind));
  if (changed) return t('Synthetic control. Only the original call ' + letter(h.control.first) + ' moved. The recorded amounts, keys and responses are unchanged.',
    '人工构造的反例。仅改变原请求 ' + letter(h.control.first) + ' 的时间，金额、幂等键和回执保持不变。');
  if (m & bit(i)) return t('Already placed at step ' + (path.indexOf(i)+1) + '. Undo to revisit a previous decision.',
    '已放在第 ' + (path.indexOf(i)+1) + ' 步，可以撤回后换一个顺序。');
  const waiting = h.parents[i] & ~m;
  if (waiting) return t(letter(first(waiting)) + ' finished before ' + letter(i) + ' began. That earlier response must be accounted for first.',
    letter(first(waiting)) + ' 在 ' + letter(i) + ' 发起前就已返回。需要先解释这个更早完成的请求。');
  if (state()[2] & bit(i)) return deadReason(i);
  if (!(state()[1] & bit(i))) {
    if (original >= 0 && original !== i && !(m & bit(original))) {
      return t('Key ' + key + ' has no receipt yet. Place ' + letter(original) + ' first to explain this ' + describe(call).toLowerCase() + '.',
               key + ' 还没有原始回执。需要先放入 ' + letter(original) + '，才能解释这次' + describe(call) + '。');
    }
    return t('The recorded response is inconsistent with the current balances or receipts.',
             '记录中的响应与当前余额或已保存的回执不符。');
  }
  const facts = {
    posted: t('Move ' + fmt(n) + ' cents from ' + a + ' to ' + b + '. Save the receipt for ' + key + '.',
              '账户 ' + a + ' 向 ' + b + ' 转入 ' + fmt(n) + ' 分，保存 ' + key + ' 的回执。'),
    rejected: call.reason === 'UNKNOWN_ACCOUNT' ? t('Unknown account. Save a rejection without moving funds.','账户不存在。保存拒绝回执，余额不变。')
      : call.reason === 'BALANCE_LIMIT' ? t('The destination cannot accept this amount.','收款余额超过上限。')
      : t('Insufficient funds in account ' + a + '. The rejection is saved.','账户 ' + a + ' 余额不足，保存拒绝回执。'),
    replay: t('Return the receipt of ' + letter(original) + ' again. No second debit.','复用 ' + letter(original) + ' 的原始回执，余额不变。'),
    conflict: t('Same key as ' + letter(original) + ', different request. HTTP 409 leaves both balances intact.',
                '与 ' + letter(original) + ' 的幂等键相同，参数不同。返回 409，两个余额不变。')
  };
  const nWays = h.states[m | bit(i)][0];
  return facts[call.kind] + t(' This leaves ' + fmt(nWays) + (nWays === 1 ? ' order.' : ' orders.'), ' 选择后还剩 ' + fmt(nWays) + ' 种顺序。');
}

function redrawCalls() {
  const m = mask(), choices = state()[1];
  const calls = h.calls.map((c, i) => changed && i === h.control.first ?
    {...c, start:h.control.start, end:h.control.end} : c);
  const span = Math.max(...calls.map(c => c.end), 1);
  set('scale', ms(span) + ' ms');
  set('mid', ms(span/2));
  set('focus', letter(selected) + '  ·  K' + calls[selected].key + '  /  HTTP ' + calls[selected].code);
  set('duration', ms(calls[selected].start) + ' – ' + ms(calls[selected].end) + ' ms');
  set('detail', reason(selected));
  const rows = calls.map((c, i) => {
    const row = el('button','lane ' + c.kind);
    row.setAttribute('aria-pressed',String(i===selected));
    if (m & bit(i)) row.classList.add('finish');
    if (choices & bit(i)) row.classList.add('available');
    if (changed && [h.control.first,h.control.retry].includes(i)) row.classList.add('marked');
    const identifier = el('span','letter');
    identifier.append(el('b','',letter(i)),el('span','','K' + c.key));
    const transfer = el('span','transfer');
    transfer.append(el('span','',c.cmd[0] + '→' + c.cmd[1]),el('b','',fmt(c.cmd[2])));
    const track = el('span','track');
    const bar = el('i','');
    bar.style.left = (100*c.start/span) + '%';
    bar.style.width = (100*(c.end-c.start)/span) + '%';
    track.append(bar);
    row.append(identifier, transfer, track, el('span','outcome', c.code + ' ' + describe(c)));
    row.title = letter(i) + ' · ' + ms(c.start) + ' – ' + ms(c.end) + ' ms';
    row.onclick = () => {
      selected = i;
      render();
      $('calls').children[i].focus({preventScroll:true});
    };
    return row;
  });
  $('calls').replaceChildren(...rows);
  $('choose').disabled = !(choices & bit(selected));
  set('choose', changed ? t('No valid order','没有合法顺序') :
    choices & bit(selected) ? t('Place ' + letter(selected) + ' next','下一步选 ' + letter(selected)) :
    m & bit(selected) ? t('Already placed','已加入序列') : t('Cannot go next','现在不能选'));
}

function render() {
  const [ways, choices] = state();
  $('round').value = index;
  $('previous').disabled = index === 0;
  $('forward').disabled = index === rounds.length-1;
  $('real').setAttribute('aria-pressed', String(!changed));
  $('fault').setAttribute('aria-pressed', String(changed));
  document.body.classList.toggle('broken',changed);
  set('progress',path.length + ' / ' + h.calls.length);
  set('count',fmt(ways));
  const a = letter(h.control.first), b = letter(h.control.retry);
  const current = balances(path);
  const complete = path.length === h.calls.length;
  if (complete && Object.keys(current).some(k => current[k] !== h.after[k])) throw new Error('Balance mismatch');
  const hint = changed ? t('Replay ' + b + ' finished before the original ' + a + ' began. The saved receipt could not exist yet.',
    '重放请求 ' + b + ' 已经返回，原请求 ' + a + ' 却尚未发起。当时还没有可供重放的回执。') :
    complete ? t('Complete. The receipts and all final balances match this order.',
    '已完成。全部回执和最终余额都与该顺序相符。') :
    t('Choose a blue letter or use Next for a valid step. Each choice narrows the possible explanations.',
    '选择蓝底字母，再确认加入。也可以点“下一步”自动选取一个仍能解释全部结果的请求。');
  set('hint',hint);
  $('slots').replaceChildren(...h.calls.map((_, j) => el('span', j<path.length?'filled':'', j<path.length?letter(path[j]):'·')));
  $('undo').disabled = !path.length;
  $('next').disabled = $('finish').disabled = !choices;
  $('balancesRows').replaceChildren(...Object.keys(current).filter(k =>
    h.calls.some(c => String(c.cmd[0])===k || String(c.cmd[1])===k)).map(k => {
    const row = el('div','account'), delta = current[k]-h.before[k];
    row.append(el('span','',t('Acct ','账户 ')+k),
      el('em',delta>0?'gain':delta<0?'loss':'',delta?(delta>0?'+':'')+fmt(delta):''),
      el('b','',fmt(current[k])));
    return row;
  }));
  const total = Object.values(current).reduce((s,x)=>s+x,0);
  set('total',t('All ' + Object.keys(current).length + ' accounts · ', '全部 ' + Object.keys(current).length + ' 个账户合计  ') + fmt(total));
  redrawCalls();
}

function selectRound(n, fault = false) {
  index = n;
  h = rounds[index];
  changed = fault;
  path = [];
  selected = fault ? h.control.first : state()[2] ? first(state()[2]) :
    state()[1] & bit(h.control.first) ? h.control.first : first(state()[1]);
  render();
}

function append(i) {
  if (!(state()[1] & bit(i))) return;
  path.push(i);
  selected = state()[1] ? first(state()[1]) : i;
}
$('round').onchange = e => selectRound(+e.target.value);
$('previous').onclick = () => selectRound(index-1);
$('forward').onclick = () => selectRound(index+1);
$('real').onclick = () => selectRound(index);
$('fault').onclick = () => selectRound(index,true);
$('language').onclick = () => { zh = !zh; labels(); render(); };
$('choose').onclick = () => { append(selected); render(); };
$('next').onclick = () => { append(first(state()[1])); render(); };
$('finish').onclick = () => {
  while (state()[1] && path.length < h.calls.length) append(first(state()[1]));
  render();
};
$('undo').onclick = () => { if (path.length) { selected = path.pop(); render(); } };
labels();
const requested = Number(location.hash.slice(1));
selectRound(Number.isInteger(requested) && requested >= 1 && requested <= rounds.length ? requested-1 : 0);
