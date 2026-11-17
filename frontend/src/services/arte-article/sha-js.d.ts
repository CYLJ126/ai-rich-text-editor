declare module 'sha.js' {
  export default function sha(algorithm: 'sha256'): {
    update(bytes: Uint8Array): void;
    digest(encoding: 'hex'): string;
  };
}
