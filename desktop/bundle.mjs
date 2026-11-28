import { build } from "esbuild";

await build({
  entryPoints: ["signal-entry.ts"],
  outfile: "signal.cjs",
  bundle: true,
  platform: "node",
  format: "cjs",
  target: "node20",
  sourcemap: false,
  // ws 的可选原生加速模块不要打进包
  external: ["bufferutil", "utf-8-validate"],
  logLevel: "info",
});
