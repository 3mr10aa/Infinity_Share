
const invoke = window.__TAURI__?.core?.invoke;
let selected = null;
let devices = [];
const $ = (id) => document.getElementById(id);
const stateLabel = {
  "online-nearby": "متصل · قريب",
  "online-remote": "متصل · بعيد",
  "offline-last-seen": "غير متصل · آخر ظهور",
  "nearby-unpaired": "قريب · غير مقترن",
};
function setStatus(text) { $("status").textContent = text; }
function renderDevices() {
  const list = $("deviceList");
  list.innerHTML = "";
  if (!devices.length) {
    list.innerHTML = '<div class="device"><div class="device-main"><div class="device-name">لا أجهزة بعد</div><div class="device-state">اضغط تحديث للبحث في الشبكة</div></div></div>';
    return;
  }
  for (const entry of devices) {
    const btn = document.createElement("button");
    btn.className = "device" + (selected?.info.deviceId === entry.info.deviceId ? " selected" : "");
    const initial = (entry.info.alias || "∞").slice(0, 1);
    btn.innerHTML = `<span class="avatar">${initial}</span><span class="device-main"><span class="device-name"></span><span class="device-state"></span></span><span class="state-dot ${entry.presence.startsWith("online") ? "online" : "offline"}"></span>`;
    btn.querySelector(".device-name").textContent = entry.info.alias;
    btn.querySelector(".device-state").textContent = stateLabel[entry.presence] || entry.presence;
    btn.onclick = () => { selected = entry; renderDevices(); renderSelected(); };
    list.appendChild(btn);
  }
}
function renderSelected() {
  if (!selected) return;
  $("selectedName").textContent = selected.info.alias;
  $("selectedState").textContent = stateLabel[selected.presence] || selected.presence;
  $("pathPill").textContent = selected.presence === "online-remote" ? "عن بُعد" : "شبكة محلية";
}
async function loadDevices() {
  if (!invoke) { setStatus("وضع المعاينة: افتح داخل التطبيق للاتصال بالنواة."); return; }
  devices = await invoke("devices");
  if (!selected && devices.length) selected = devices[0];
  renderDevices(); renderSelected();
}
async function refresh() {
  if (!invoke) return;
  $("refreshBtn").disabled = true;
  try {
    const result = await invoke("refresh");
    devices = result.devices;
    if (!selected && devices.length) selected = devices[0];
    renderDevices(); renderSelected();
    const d = result.diagnostics;
    $("diagnostics").textContent = `واجهات: ${d.interfaces.length} · multicast أُرسل ${d.multicastSent} واستُقبل ${d.multicastReceived} · mDNS ${d.mdnsResponsesReceived} · فحص TCP ${d.tcpProbesSent}/${d.tcpResponsesReceived}` + (d.errors.length ? `\n${d.errors.join("\n")}` : "");
  } catch (e) { setStatus(String(e)); }
  $("refreshBtn").disabled = false;
}
function requirePeer() {
  if (!selected) { setStatus("اختر جهازاً أولاً."); return null; }
  return selected.info.deviceId;
}
async function sendText(clipboard=false) {
  const peer = requirePeer(); if (!peer || !invoke) return;
  const text = $("textInput").value.trim();
  if (!text) { setStatus("اكتب أو الصق نصاً أولاً."); return; }
  $("queueState").textContent = "جارٍ الإرسال";
  try {
    const receipt = await invoke(clipboard ? "send_clipboard" : "send_text", { peer, text });
    $("transferName").textContent = receipt.payloadName;
    $("transferMeta").textContent = `${receipt.sentChunks}/${receipt.totalChunks} جزء · استُكمل ${receipt.resumedChunks}`;
    $("progressBar").style.width = "100%";
    $("speed").textContent = `${(receipt.throughputBytesPerSec/1048576).toFixed(1)} MiB/s`;
    $("queueState").textContent = "اكتمل";
  } catch (e) { $("queueState").textContent = "فشل"; setStatus(String(e)); }
}
async function sendPath(path, kind) {
  const peer = requirePeer(); if (!peer || !invoke) return;
  $("queueState").textContent = "جارٍ الإرسال";
  try {
    const receipt = await invoke("send_file", { peer, path, kind });
    $("transferName").textContent = receipt.payloadName;
    $("transferMeta").textContent = `${receipt.sentChunks}/${receipt.totalChunks} جزء · استُكمل ${receipt.resumedChunks}`;
    $("progressBar").style.width = "100%";
    $("speed").textContent = `${(receipt.throughputBytesPerSec/1048576).toFixed(1)} MiB/s`;
    $("queueState").textContent = "اكتمل";
  } catch (e) { $("queueState").textContent = "فشل"; setStatus(String(e)); }
}
$("refreshBtn").onclick = refresh;
$("sendTextBtn").onclick = () => sendText(false);
$("textSlot").onclick = () => $("textInput").focus();
$("clipboardSlot").onclick = async () => {
  try { $("textInput").value = await navigator.clipboard.readText(); await sendText(true); }
  catch { setStatus("الصق بـ Ctrl+V في خانة النص."); $("textInput").focus(); }
};
$("imageSlot").onclick = () => $("imageInput").click();
$("fileSlot").onclick = () => $("fileInput").click();
$("imageInput").onchange = (e) => { const f=e.target.files[0]; if (f?.path) sendPath(f.path,"image"); else if(f) setStatus("مسار الملف غير متاح في هذه المعاينة."); };
$("fileInput").onchange = (e) => { const f=e.target.files[0]; if (f?.path) sendPath(f.path,"file"); else if(f) setStatus("مسار الملف غير متاح في هذه المعاينة."); };
let webdropOn = false;
$("webdropToggle").onclick = async () => {
  if (!invoke) { setStatus("WebDrop يعمل داخل التطبيق."); return; }
  try {
    if (webdropOn) {
      await invoke("webdrop_stop");
      webdropOn = false;
      $("webdropState").textContent = "متوقف";
      $("webdropQr").innerHTML = ""; $("webdropUrl").textContent = "";
      $("webdropToggle").textContent = "تفعيل الجلسة";
    } else {
      const info = await invoke("webdrop_start");
      webdropOn = true;
      $("webdropState").textContent = "جلسة نشطة · تنتهي تلقائياً";
      $("webdropQr").innerHTML = info.qrSvg;
      $("webdropUrl").textContent = info.urls[0] || "";
      $("webdropToggle").textContent = "إيقاف الجلسة";
    }
  } catch (e) { setStatus(String(e)); }
};
$("addPeerBtn").onclick = async () => {
  if (!invoke) return;
  const ip = $("peerIp").value.trim(); if (!ip) return;
  try {
    const observed = await invoke("add_peer", { ip });
    setStatus(`وُجد ${observed.info.alias} عبر IP مباشر`);
    await loadDevices();
  } catch (e) { setStatus(String(e)); }
};
async function showSas() {
  if (!invoke) return;
  const sas = await invoke("pairing_sas");
  if (sas) $("sasState").textContent = `رمز التحقق SAS: ${sas.sasCode} — قارنه بالرمز على الجهاز الآخر`;
}
$("familyBtn").onclick = () => $("familyPanel").classList.toggle("open");
document.addEventListener("paste", async (e) => {
  const text = e.clipboardData?.getData("text");
  if (text && document.activeElement !== $("textInput")) { $("textInput").value = text; await sendText(true); }
});
(async () => {
  if (invoke) {
    const id = await invoke("identity");
    $("localStatus").textContent = `${id.alias} · محلي وجاهز · منفذ ${id.tcpPort}`;
  }
  await loadDevices();
  await showSas();
})();
