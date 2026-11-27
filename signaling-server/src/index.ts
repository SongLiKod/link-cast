import { loadConfig } from "./config.ts";
import { createAppServer } from "./server.ts";

const config = loadConfig();
const app = createAppServer(config);

app.listen().then((port) => {
  console.log(`[linkcast] signaling server ready on :${port}`);
  console.log(`[linkcast] health: http://127.0.0.1:${port}/healthz  stats: http://127.0.0.1:${port}/stats`);
});

async function shutdown(signal: string): Promise<void> {
  console.log(`[linkcast] ${signal} received, shutting down`);
  try {
    await app.close();
  } finally {
    process.exit(0);
  }
}

process.on("SIGINT", () => void shutdown("SIGINT"));
process.on("SIGTERM", () => void shutdown("SIGTERM"));
