import {connect, createServer} from 'node:net';
import {pathToFileURL} from 'node:url';

export function forward(source, destination, delayForChunk) {
  const queue = [];
  const highWaterMark = 512 * 1024;
  let queuedBytes = 0;
  let writable = true;
  let ended = false;
  let timer;

  function flush() {
    clearTimeout(timer);
    timer = undefined;
    if (destination.destroyed) return;
    while (writable && queue.length && queue[0].readyAt <= performance.now()) {
      const {chunk} = queue.shift();
      queuedBytes -= chunk.length;
      writable = destination.write(chunk);
    }
    if (writable && queue.length) {
      timer = setTimeout(flush, Math.max(1, queue[0].readyAt - performance.now()));
    } else if (!queue.length && ended && !destination.writableEnded) {
      destination.end();
    }
    if (!ended && writable && queuedBytes < highWaterMark) source.resume();
    else if (!ended) source.pause();
  }

  source.on('data', chunk => {
    // Delay from arrival time, so fragments of a single MySQL/TLS response can overlap in transit.
    queue.push({chunk, readyAt: performance.now() + delayForChunk()});
    queuedBytes += chunk.length;
    flush();
  }).on('end', () => {
    ended = true;
    flush();
  });
  destination.on('drain', () => {
    writable = true;
    flush();
  });
  return () => clearTimeout(timer);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const delay = Number(process.argv[2]);
  if (!Number.isSafeInteger(delay) || delay < 1 || delay > 100) {
    throw new Error('Set one-way TCP delay between 1 and 100 ms');
  }
  let enabled = process.env.ARTE_PERF_DEFER_DELAY !== 'true';
  process.on('SIGUSR1', () => {
    enabled = true;
    console.info(`Enabled ${delay} ms one-way database delay`);
  });

  const delayForChunk = () => enabled ? delay : 0;
  createServer({allowHalfOpen: true}, client => {
    const mysql = connect({host: 'perf-mysql', port: 3306, allowHalfOpen: true});
    const stopRequest = forward(client, mysql, delayForChunk);
    const stopResponse = forward(mysql, client, delayForChunk);
    const abort = () => {
      stopRequest();
      stopResponse();
      client.destroy();
      mysql.destroy();
    };
    let closed = 0;
    for (const socket of [client, mysql]) {
      socket.setNoDelay(true);
      socket.on('error', abort).on('close', () => {
        if (++closed === 2) {
          stopRequest();
          stopResponse();
        }
      });
    }
  }).listen(3306);
}
