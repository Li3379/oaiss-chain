/**
 * e2e 专用前端宿主：用 Vite 的编程式 API 起 dev server。
 *
 * 为什么不用 `npx vite`：
 * 本仓的 `scripts/lifecycle/stop-all.*` 会「按命令行里是否含 vite」强杀所有
 * node 进程。并行会话一旦跑一次 stop-all，Playwright 托管的 `npx vite`
 * 就会被连坐杀掉，表现为测试跑到一半满屏 ERR_CONNECTION_REFUSED —— 看起来
 * 像页面坏了，实际是测试宿主被杀。本脚本的命令行只有 `node .../serve-app.mjs`，
 * 不含 vite 字样，因此不会被误杀；行为仍与 `vite` 完全一致（含 server.proxy）。
 *
 * 用法：node tests/e2e/serve-app.mjs [port]
 */
import { createServer } from 'vite'

const port = Number(process.argv[2] || 5199)

const server = await createServer({
  server: {
    host: '127.0.0.1',
    port,
    strictPort: true,
  },
})

await server.listen()
server.printUrls()

const shutdown = async () => {
  try {
    await server.close()
  } finally {
    process.exit(0)
  }
}

process.on('SIGTERM', shutdown)
process.on('SIGINT', shutdown)
