const { contextBridge, ipcRenderer } = require("electron");

function argValue(prefix) {
  const arg = process.argv.find((item) => item.startsWith(prefix));
  return arg ? arg.slice(prefix.length) : undefined;
}

const receiverBase = argValue("--linkcast-receiver-base=");
const signalPort = argValue("--linkcast-signal-port=");
const signalingUrl = argValue("--linkcast-signaling-url=");

if (receiverBase) contextBridge.exposeInMainWorld("__LINKCAST_RECEIVER_BASE__", receiverBase);
if (signalPort) contextBridge.exposeInMainWorld("__LINKCAST_SIGNAL_PORT__", signalPort);
if (signalingUrl) contextBridge.exposeInMainWorld("__LINKCAST_SIGNALING_URL__", signalingUrl);

contextBridge.exposeInMainWorld("LinkCastDesktop", {
  lastDownload: () => ipcRenderer.invoke("linkcast:last-download"),
  showItemInFolder: (filePath) => ipcRenderer.invoke("linkcast:show-item", filePath),
  openPath: (filePath) => ipcRenderer.invoke("linkcast:open-path", filePath),
  onDownloadDone: (cb) => {
    const handler = (_event, info) => cb(info);
    ipcRenderer.on("linkcast:download-done", handler);
    return () => ipcRenderer.removeListener("linkcast:download-done", handler);
  },
});
