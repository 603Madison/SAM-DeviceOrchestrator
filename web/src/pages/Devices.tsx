import { useCallback, useEffect, useRef, useState } from "react";
import {
  BatteryCharging, BatteryFull, BatteryLow, BatteryMedium, BellOff, BellRing, ClipboardPaste, FileUp, Laptop, Link2, Lock, MessageSquare,
  MonitorSmartphone, MoreHorizontal, Pencil, Smartphone, Trash2,
} from "lucide-react";
import { api } from "../lib/api";
import { ago, fileSize, percent, webAddress } from "../lib/format";
import { newFileKey, sealFile, sealedSize } from "../lib/fileSeal";
import { canSeal, seal, toBase64 } from "../lib/seal";
import type { Battery, Device, DeviceKind, Payload } from "../lib/types";
import { Button, Empty, ErrorNotice, errorToast, Field, Menu, Modal, PageHeader, Spinner, toast } from "../components/ui";

/** How often the list is fetched again while the tab is in view: the web page has no live line. */
const REFRESH_MS = 10_000;

/** How long the server keeps each kind for a device that's away, in seconds (docs/PROTOCOL.md). */
const KEEP = { link: 7 * 24 * 3600, clipboard: 600, ring: 300, lock: 300, text: 600 } as const;

/** The most text that fits in one sealed message, in bytes once written as JSON (the server takes 64 KB sealed). */
const MOST_TEXT = 47_000;

const utf8 = (text: string) => new TextEncoder().encode(JSON.stringify(text)).length;

const KIND_NAMES: Record<DeviceKind, string> = { LINUX: "Computer", ANDROID: "Phone", OTHER: "Device" };

function KindIcon({ kind, size = 24 }: { kind: DeviceKind; size?: number }) {
  if (kind === "LINUX") return <Laptop size={size} aria-hidden="true" />;
  if (kind === "ANDROID") return <Smartphone size={size} aria-hidden="true" />;
  return <MonitorSmartphone size={size} aria-hidden="true" />;
}

/** The person's devices, fetched again every few seconds while the tab is in view. */
function useDevices() {
  const [devices, setDevices] = useState<Device[]>();
  const [error, setError] = useState<string | null>(null);
  const latest = useRef(0);
  const load = useCallback(async () => {
    const mine = ++latest.current;
    try {
      const list = await api.devices();
      // An older answer never replaces a newer one (a rename, then a slow refresh).
      if (mine === latest.current) { setDevices(list); setError(null); }
    } catch (e) {
      if (mine === latest.current) setError(e instanceof Error ? e.message : String(e));
    }
  }, []);
  useEffect(() => {
    void load();
    const timer = window.setInterval(() => { if (document.visibilityState === "visible") void load(); }, REFRESH_MS);
    const onVisible = () => { if (document.visibilityState === "visible") void load(); };
    document.addEventListener("visibilitychange", onVisible);
    return () => { window.clearInterval(timer); document.removeEventListener("visibilitychange", onVisible); };
  }, [load]);
  return { devices, error, reload: load, setDevices };
}

/** Seals [payload] for [device] here in the browser and sends it; says where it got to. */
async function send(device: Device, payload: Payload, keepSeconds: number, collapseKey?: string): Promise<boolean> {
  const sealed = await seal(JSON.stringify(payload), device.publicKey, device.id);
  const sent = await api.send({ to: { [device.id]: sealed }, ttlSeconds: keepSeconds, ...(collapseKey ? { collapseKey } : {}) });
  if (sent.unknown?.includes(device.id)) throw new Error(`${device.name} has been removed`);
  return sent.delivered.includes(device.id);
}

export function Devices() {
  const { devices, error, reload, setDevices } = useDevices();
  const [sendingLink, setSendingLink] = useState<Device | null>(null);
  const [sendingText, setSendingText] = useState<Device | null>(null);
  const [sendingFile, setSendingFile] = useState<Device | null>(null);
  const [texting, setTexting] = useState<Device | null>(null);
  const [locking, setLocking] = useState<Device | null>(null);
  const [renaming, setRenaming] = useState<Device | null>(null);
  const [removing, setRemoving] = useState<Device | null>(null);
  /** Devices this page asked to ring, until it asks them to stop. */
  const [ringing, setRinging] = useState<Set<string>>(new Set());
  const sealing = canSeal();

  const ring = async (device: Device, on: boolean) => {
    try {
      const there = await send(device, { type: "ring", on }, KEEP.ring, "ring");
      setRinging((before) => { const next = new Set(before); if (on) next.add(device.id); else next.delete(device.id); return next; });
      if (on) toast(there ? `${device.name} is ringing` : `${device.name} is away. It'll ring if it's back in the next few minutes.`);
      else toast(`Asked ${device.name} to stop`);
    } catch (e) { errorToast(e); }
  };

  const sorted = [...(devices ?? [])].sort((a, b) => Number(b.online) - Number(a.online) || b.lastSeenAt - a.lastSeenAt);

  return (
    <div className="page devices-page">
      <PageHeader title="Devices" subtitle={devices && devices.length > 0 ? "Everything you're signed in on" : undefined} />
      {error && <ErrorNotice message={error} onRetry={() => void reload()} />}
      {!devices && !error && <div className="center-pad"><Spinner size={28} /></div>}
      {devices && devices.length === 0 && (
        <section className="panel-card">
          <Empty icon={<MonitorSmartphone />} title="No devices yet">
            <p>Sign in once on a device, and every app on it is signed in. Your devices then share notifications, the clipboard and links.</p>
            <ul className="steps">
              <li><Smartphone size={18} aria-hidden="true" /><span>On a phone, install the SuperAwesomeMagicalOrchestrator app and sign in.</span></li>
              <li><Laptop size={18} aria-hidden="true" /><span>On SuperAwesomeMagicalLinux, open Settings › Account.</span></li>
            </ul>
          </Empty>
        </section>
      )}
      {devices && devices.length > 0 && !sealing && (
        <div className="notice notice-quiet">
          Sending from this page needs a secure address (https), because what you send is sealed here in your browser. Your devices can still send to each other.
        </div>
      )}
      <div className="device-grid">
        {sorted.map((device) => {
          const can = (what: string) => sealing && device.capabilities.includes(what);
          const isRinging = ringing.has(device.id);
          return (
            <section key={device.id} className="panel-card device-card" aria-label={device.name}>
              <div className="device-head">
                <span className={`device-icon ${device.online ? "is-online" : ""}`}><KindIcon kind={device.kind} /></span>
                <div className="device-titles">
                  <h2 className="device-name">{device.name}</h2>
                  <p className="device-model">{device.model ? `${KIND_NAMES[device.kind]} · ${device.model}` : KIND_NAMES[device.kind]}</p>
                </div>
                <Menu label={`More for ${device.name}`} trigger={<MoreHorizontal size={20} />} items={[
                  ...(can("lock") ? [{ label: "Lock", icon: <Lock size={18} />, onSelect: () => setLocking(device) }] : []),
                  ...(can("texts") ? [{ label: "Text someone from it", icon: <MessageSquare size={18} />, onSelect: () => setTexting(device) }] : []),
                  { label: "Rename", icon: <Pencil size={18} />, onSelect: () => setRenaming(device) },
                  { label: "Remove", icon: <Trash2 size={18} />, danger: true, onSelect: () => setRemoving(device) },
                ]} />
              </div>
              <div className="device-status">
                <span className={`presence ${device.online ? "is-online" : ""}`}>
                  <span className="presence-dot" aria-hidden="true" />
                  {device.online ? "Connected now" : `Last seen ${ago(device.lastSeenAt)}`}
                </span>
                {device.battery && <BatteryLine battery={device.battery} />}
              </div>
              {(can("links") || can("clipboard") || can("files") || can("ring")) && (
                <div className="device-actions">
                  {can("links") && <Button onClick={() => setSendingLink(device)}><Link2 size={18} /> Send a link</Button>}
                  {can("clipboard") && <Button onClick={() => setSendingText(device)}><ClipboardPaste size={18} /> Send text</Button>}
                  {can("files") && <Button onClick={() => setSendingFile(device)}><FileUp size={18} /> Send a file</Button>}
                  {can("ring") && (isRinging
                    ? <Button variant="primary" onClick={() => void ring(device, false)}><BellOff size={18} /> Stop ringing</Button>
                    : <Button onClick={() => void ring(device, true)}><BellRing size={18} /> Ring</Button>)}
                </div>
              )}
            </section>
          );
        })}
      </div>
      {sendingLink && <SendLink device={sendingLink} onClose={() => setSendingLink(null)} />}
      {sendingText && <SendText device={sendingText} onClose={() => setSendingText(null)} />}
      {sendingFile && <SendFile device={sendingFile} onClose={() => setSendingFile(null)} />}
      {texting && <SendSms device={texting} onClose={() => setTexting(null)} />}
      {locking && (
        <Modal title={`Lock ${locking.name}?`} onClose={() => setLocking(null)} footer={<>
          <Button variant="ghost" onClick={() => setLocking(null)}>Cancel</Button>
          <Button variant="primary" onClick={async () => {
            try {
              const there = await send(locking, { type: "lock" }, KEEP.lock, "lock");
              toast(there ? `Locking ${locking.name}` : `${locking.name} is away. It locks if it's back in the next few minutes.`);
              setLocking(null);
            } catch (e) { errorToast(e); }
          }}>Lock</Button>
        </>}>
          <p>Whoever is at it needs its password to carry on. What's open stays open.</p>
        </Modal>
      )}
      {renaming && (
        <Rename device={renaming} onClose={() => setRenaming(null)}
          onRenamed={(d) => { setDevices((devices ?? []).map((x) => (x.id === d.id ? { ...x, name: d.name } : x))); setRenaming(null); void reload(); }} />
      )}
      {removing && (
        <Modal title={`Remove ${removing.name}?`} onClose={() => setRemoving(null)} footer={<>
          <Button variant="ghost" onClick={() => setRemoving(null)}>Cancel</Button>
          <Button variant="danger" onClick={async () => {
            try {
              await api.removeDevice(removing.id);
              setDevices((devices ?? []).filter((x) => x.id !== removing.id));
              toast(`Removed ${removing.name}`);
              setRemoving(null);
              void reload();
            } catch (e) { errorToast(e); }
          }}>Remove</Button>
        </>}>
          <p>This signs {removing.name} out. Its apps stay signed in until you sign out of them there, and anything waiting to be sent to it is dropped. You can sign it in again any time.</p>
        </Modal>
      )}
    </div>
  );
}

function BatteryLine({ battery }: { battery: Battery }) {
  const Icon = battery.charging ? BatteryCharging : battery.level >= 70 ? BatteryFull : battery.level >= 25 ? BatteryMedium : BatteryLow;
  return (
    <span className={`battery ${!battery.charging && battery.level < 15 ? "is-low" : ""}`}>
      <Icon size={20} aria-hidden="true" />
      <span>{percent(battery.level)}{battery.charging ? " · charging" : ""}</span>
    </span>
  );
}

function SendLink({ device, onClose }: { device: Device; onClose: () => void }) {
  const [text, setText] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const save = async () => {
    const url = webAddress(text);
    if (!url) { setError("That doesn't look like a web address. Try something like example.com/page."); return; }
    setBusy(true);
    try {
      const there = await send(device, { type: "link", url, title: "" }, KEEP.link);
      toast(there ? `Sent to ${device.name}` : `${device.name} is away. It'll open the link when it's back.`);
      onClose();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={`Send a link to ${device.name}`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} disabled={text.trim() === ""} onClick={save}>Send</Button></>}>
      <form className="form-stack" onSubmit={(e) => { e.preventDefault(); void save(); }}>
        <Field label="Link" help={error ? undefined : "It opens there. Sealed in your browser, so only that device can read it."}>
          <input autoFocus inputMode="url" autoCapitalize="none" autoCorrect="off" spellCheck={false} placeholder="https://" value={text}
            onChange={(e) => { setText(e.target.value); setError(null); }} />
        </Field>
        {error && <div className="notice notice-error" role="alert">{error}</div>}
        <button type="submit" hidden />
      </form>
    </Modal>
  );
}

function SendText({ device, onClose }: { device: Device; onClose: () => void }) {
  const [text, setText] = useState("");
  const [busy, setBusy] = useState(false);
  const tooLong = utf8(text) > MOST_TEXT;
  const save = async () => {
    if (text === "" || tooLong) return;
    setBusy(true);
    try {
      const there = await send(device, { type: "clipboard", text }, KEEP.clipboard, "clipboard");
      toast(there ? `On ${device.name}'s clipboard` : `${device.name} is away. It gets this if it's back within ten minutes.`);
      onClose();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={`Send text to ${device.name}`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} disabled={text === "" || tooLong} onClick={save}>Send</Button></>}>
      <div className="form-stack">
        <Field label="Text" help="It lands on that device's clipboard, ready to paste. Sealed in your browser, so only that device can read it.">
          <textarea autoFocus rows={4} value={text} onChange={(e) => setText(e.target.value)} />
        </Field>
        {tooLong && <div className="notice notice-error" role="alert">That's too much for one go. Send it as a file, or in parts.</div>}
      </div>
    </Modal>
  );
}

/** Picks a file, encrypts it here, sends it, and tells the device where to find it and with what key. */
function SendFile({ device, onClose }: { device: Device; onClose: () => void }) {
  const [file, setFile] = useState<File | null>(null);
  const [most, setMost] = useState<number>();
  const [done, setDone] = useState<{ what: string; part: number } | null>(null);
  const stop = useRef<AbortController | null>(null);
  useEffect(() => {
    api.fileLimits().then((l) => setMost(l.maxBytes)).catch(() => {});
    return () => stop.current?.abort();
  }, []);
  const tooBig = file !== null && most !== undefined && sealedSize(file.size) > most;
  const save = async () => {
    if (!file || tooBig) return;
    const abort = new AbortController();
    stop.current = abort;
    try {
      const key = newFileKey();
      setDone({ what: "Sealing", part: 0 });
      const sealed = await sealFile(file, key, (n) => { if (!abort.signal.aborted) setDone({ what: "Sealing", part: file.size ? n / file.size : 1 }); });
      if (abort.signal.aborted) return;
      setDone({ what: "Sending", part: 0 });
      const kept = await api.sendFile([device.id], sealed, (n) => setDone({ what: "Sending", part: n / sealed.size }), abort.signal);
      const keep = Math.max(60, Math.floor((kept.expiresAt - Date.now()) / 1000));
      const there = await send(device, { type: "file", id: kept.id, key: toBase64(key), name: file.name, size: file.size, mime: file.type }, keep);
      toast(there ? `Sent to ${device.name}` : `${device.name} is away. It gets the file when it's back.`);
      onClose();
    } catch (e) {
      if (!abort.signal.aborted) { errorToast(e); setDone(null); }
    }
  };
  return (
    <Modal title={`Send a file to ${device.name}`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>{done ? "Stop" : "Cancel"}</Button><Button variant="primary" busy={done !== null} disabled={!file || tooBig} onClick={save}>Send</Button></>}>
      <div className="form-stack">
        <Field label="File" help="It lands in that device's Downloads. Sealed in your browser, so only that device can open it.">
          <input type="file" disabled={done !== null} onChange={(e) => setFile(e.target.files?.[0] ?? null)} />
        </Field>
        {file && !tooBig && <p className="muted">{fileSize(file.size)}</p>}
        {tooBig && most !== undefined && <div className="notice notice-error" role="alert">That's bigger than this server takes ({fileSize(most)}).</div>}
        {done && (
          <div className="progress-line">
            <progress value={done.part} max={1} aria-label={done.what} /><span className="muted">{done.what} · {percent(done.part * 100)}</span>
          </div>
        )}
      </div>
    </Modal>
  );
}

/** A text message (SMS) from a phone that allows it. */
function SendSms({ device, onClose }: { device: Device; onClose: () => void }) {
  const [to, setTo] = useState("");
  const [body, setBody] = useState("");
  const [busy, setBusy] = useState(false);
  const ready = /^\+?[0-9 ().-]{3,24}$/.test(to.trim()) && body.trim() !== "";
  const save = async () => {
    setBusy(true);
    try {
      const there = await send(device, { type: "text", to: to.trim(), body }, KEEP.text);
      toast(there ? `${device.name} is sending it` : `${device.name} is away. It sends the text if it's back within ten minutes.`);
      onClose();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={`Text from ${device.name}`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} disabled={!ready} onClick={save}>Send</Button></>}>
      <div className="form-stack">
        <Field label="To"><input autoFocus type="tel" autoComplete="off" value={to} onChange={(e) => setTo(e.target.value)} /></Field>
        <Field label="Message" help="It goes from that phone's own number, and your phone plan may charge for it.">
          <textarea rows={3} maxLength={1000} value={body} onChange={(e) => setBody(e.target.value)} />
        </Field>
      </div>
    </Modal>
  );
}

function Rename({ device, onClose, onRenamed }: { device: Device; onClose: () => void; onRenamed: (d: Device) => void }) {
  const [name, setName] = useState(device.name);
  const [busy, setBusy] = useState(false);
  const save = async () => {
    setBusy(true);
    try { onRenamed(await api.renameDevice(device.id, name.trim())); toast("Renamed"); }
    catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={`Rename ${device.name}`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} disabled={name.trim() === "" || name.trim() === device.name} onClick={save}>Save</Button></>}>
      <form className="form-stack" onSubmit={(e) => { e.preventDefault(); if (name.trim() !== "" && name.trim() !== device.name) void save(); }}>
        <Field label="Name" help="What your other devices call it."><input autoFocus value={name} maxLength={60} onChange={(e) => setName(e.target.value)} /></Field>
        <button type="submit" hidden />
      </form>
    </Modal>
  );
}
