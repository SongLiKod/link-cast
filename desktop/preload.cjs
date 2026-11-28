const { contextBridge } = require("electron");

const ARG_PREFIX = "--linkcast-receiver-base=";
const arg = process.argv.find((item) => item.startsWith(ARG_PREFIX));
if (arg) {
  contextBridge.exposeInMainWorld("__LINKCAST_RECEIVER_BASE__", arg.slice(ARG_PREFIX.length));
}
