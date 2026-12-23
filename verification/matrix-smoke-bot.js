// CI 无头矩阵机器人（mineflayer，离线模式）：接收命令文件中的聊天命令并记录全部消息与坐标。
// 用法：node matrix-smoke-bot.js <port> <username> <mcVersion> <logFile> <cmdFile> <stopFile> [modulesDir]
const fs = require('fs');
const port = Number(process.argv[2]);
const username = process.argv[3];
const version = process.argv[4] || '26.3';
const logFile = process.argv[5];
const cmdFile = process.argv[6];
const stopFile = process.argv[7];
const modulesDir = process.argv[8] || process.env.XRS_BOT_MODULES || '/home/user/tools/bot/node_modules';
const mineflayer = require(modulesDir + '/mineflayer');
const out = fs.createWriteStream(logFile, { flags: 'a' });
const write = (s) => out.write(s + '\n');
const t = () => new Date().toISOString().slice(11, 19);
const bot = mineflayer.createBot({ host: '127.0.0.1', port, username, version, auth: 'offline', physicsEnabled: false });
bot.on('login', () => write(`${t()} LOGIN`));
bot.on('spawn', () => {
  const p = bot.entity ? bot.entity.position : null;
  write(`${t()} SPAWN ${p ? `${p.x.toFixed(2)} ${p.y.toFixed(2)} ${p.z.toFixed(2)}` : ''}`);
  write(`${t()} READY`);
});
bot.on('message', (m) => {
  const s = m.toString();
  if (s) write(`${t()} MSG ${s.replace(/\r?\n/g, ' | ')}`);
});
bot.on('kicked', (r) => write(`${t()} KICK ${JSON.stringify(r)}`));
bot.on('error', (e) => write(`${t()} ERR ${e && (e.stack || e.message)}`));
bot.on('end', (r) => { write(`${t()} END ${r || ''}`); out.end(); process.exit(0); });

const timer = setInterval(() => {
  if (!bot.entity) return;
  const p = bot.entity.position;
  write(`${t()} POS ${p.x.toFixed(2)} ${p.y.toFixed(2)} ${p.z.toFixed(2)}`);
}, 1000);

let processed = 0;
let queue = [];
let sending = false;
function drain() {
  if (sending || queue.length === 0) return;
  sending = true;
  const line = queue.shift();
  write(`${t()} SEND ${line}`);
  try { bot.chat(line.startsWith('/') ? line : '/' + line); } catch (e) { write(`${t()} SEND_ERR ${e.message}`); }
  setTimeout(() => { sending = false; drain(); }, 700);
}
setInterval(() => {
  try {
    if (!fs.existsSync(cmdFile)) return;
    const lines = fs.readFileSync(cmdFile, 'utf8').split(/\r?\n/).filter((x) => x.length > 0);
    while (processed < lines.length) {
      queue.push(lines[processed].trim());
      processed++;
    }
    drain();
  } catch (e) { write(`${t()} CMD_POLL_ERR ${e.message}`); }
}, 150);

let quitting = false;
function stop() {
  if (quitting) return;
  quitting = true;
  clearInterval(timer);
  try { bot.quit(); } catch (e) { /* ignore */ }
  setTimeout(() => { out.end(); process.exit(0); }, 800);
}
setInterval(() => { if (stopFile && fs.existsSync(stopFile)) stop(); }, 250);
setTimeout(stop, 240000);
