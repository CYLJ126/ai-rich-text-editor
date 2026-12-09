import {connect, createServer} from 'node:net';
import {Transform} from 'node:stream';

const delay = Number(process.argv[2]);
if (!Number.isSafeInteger(delay) || delay < 1 || delay > 100) {
  throw new Error('Set one-way TCP delay between 1 and 100 ms');
}

function delayedStream() {
  return new Transform({transform(chunk, _encoding, done) {
    setTimeout(() => done(null, chunk), delay);
  }});
}

createServer(client => {
  const mysql = connect({host: 'perf-mysql', port: 3306});
  const request = delayedStream();
  const response = delayedStream();
  const close = () => {
    client.destroy();
    mysql.destroy();
    request.destroy();
    response.destroy();
  };
  for (const socket of [client, mysql]) {
    socket.setNoDelay(true);
    socket.on('error', close).on('close', close);
  }
  client.pipe(request).pipe(mysql);
  mysql.pipe(response).pipe(client);
}).listen(3306);
