/*
 * Encrypting a file for its way through the server (docs/PROTOCOL.md, "Files"): 256 KiB pieces, each
 * AES-256-GCM with its number and whether it's the last as the nonce. The same as `FileSeal` in shared/
 * (Kotlin) and the Linux agent's. WebCrypto only, and no imports but seal's, so node can run it for the tests.
 */

export const PIECE = 256 * 1024;
const TAG = 16;

/** How big a file of [size] bytes is once encrypted. */
export function sealedSize(size: number): number {
  return size + TAG * Math.max(1, Math.ceil(size / PIECE));
}

function nonce(piece: number, last: boolean): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(new ArrayBuffer(12));
  new DataView(out.buffer).setBigUint64(3, BigInt(piece));
  out[11] = last ? 1 : 0;
  return out;
}

export function newFileKey(): Uint8Array<ArrayBuffer> {
  return crypto.getRandomValues(new Uint8Array(new ArrayBuffer(32)));
}

/**
 * [file] encrypted with [key], as a Blob. Pieces are read, encrypted and handed to the browser a few
 * megabytes at a time (it keeps big Blobs on disk), so a big file doesn't have to fit in memory.
 */
export async function sealFile(file: Blob, key: Uint8Array<ArrayBuffer>, progress: (done: number) => void = () => {}): Promise<Blob> {
  const aes = await crypto.subtle.importKey("raw", key, "AES-GCM", false, ["encrypt"]);
  const pieces = Math.max(1, Math.ceil(file.size / PIECE));
  const kept: Blob[] = [];
  let some: ArrayBuffer[] = [];
  for (let i = 0; i < pieces; i++) {
    const plain = await file.slice(i * PIECE, (i + 1) * PIECE).arrayBuffer();
    some.push(await crypto.subtle.encrypt({ name: "AES-GCM", iv: nonce(i, i === pieces - 1), tagLength: TAG * 8 }, aes, plain));
    if (some.length === 32) { kept.push(new Blob(some)); some = []; }
    progress(Math.min(file.size, (i + 1) * PIECE));
  }
  return new Blob([...kept, ...some], { type: "application/octet-stream" });
}
