const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('DesktopBridge', {
  nasGet: () => ipcRenderer.invoke('nas:get'),
  nasSet: (o) => ipcRenderer.invoke('nas:set', o),
  nasTest: () => ipcRenderer.invoke('nas:test'),
  nasPut: (path, b64) => ipcRenderer.invoke('nas:put', path, b64),
  save: (name, b64) => ipcRenderer.invoke('file:save', name, b64)
});
