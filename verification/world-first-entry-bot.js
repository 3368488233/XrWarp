// XrWarp 按世界首次进入验收用无头机器人（mineflayer，离线模式，仅用于本地真机矩阵）。
// 用法：node world-first-entry-bot.js <port> <username> <mcVersion> <lifetimeMs> <logFile> <stopFile> [modulesDir]
const fs = require('fs');
const port = Number(process.argv[2]);
const username = process.argv[3];
const version = process.argv[4] || '26.3';
const lifetime = Number(process.argv[5] || 30000);
const logFile = process.argv[6];
const stopFile = process.argv[7];
const modulesDir = process.argv[8] || process.env.XRS_BOT_MODULES || '/home/user/tools/bot/node_modules';
const mineflayer = require(modulesDir + '/mineflayer');
const out = fs.createWriteStream(logFile, { flags: 'a' });
const write = (s) => { out.write(s + '\n'); };
const t = () => new Date().toISOString().slice(11, 19);
const bot = mineflayer.createBot({ host: '127.0.0.1', port, username, version, auth: 'offline', physicsEnabled: false });
bot.on('login', () => write(`${t()} LOGIN`));
bot.on('spawn', () => write(`${t()} SPAWN ${bot.game.dimension} ${bot.entity ? JSON.stringify(bot.entity.position) : ''}`));
bot.on('message', (m) => {
  const s = m.toString();
  if (s.includes('[XrWarp]') || s.includes('joined the game')) write(`${t()} MSG ${s}`);
});
bot.on('kicked', (r) => write(`${t()} KICK ${JSON.stringify(r)}`));
bot.on('error', (e) => write(`${t()} ERR ${e && (e.stack || e.message)}`));
bot.on('end', (r) => { write(`${t()} END ${r || ''}`); out.end(); process.exit(0); });
const timer = setInterval(() => {
  if (!bot.entity) return;
  const p = bot.entity.position;
  write(`${t()} POS ${bot.game.dimension} ${p.x.toFixed(2)} ${p.y.toFixed(2)} ${p.z.toFixed(2)} hp ${bot.health}`);
}, 1000);
let quitting = false;
function stop(code) {
  if (quitting) return; quitting = true;
  clearInterval(timer);
  try { bot.quit(); } catch (e) {}
  setTimeout(() => { out.end(); process.exit(code); }, 800);
}
setTimeout(() => stop(0), lifetime);
if (stopFile) setInterval(() => { if (fs.existsSync(stopFile)) stop(0); }, 300);
