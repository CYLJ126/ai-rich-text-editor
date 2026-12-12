import {once} from 'node:events';
import {PassThrough, Writable} from 'node:stream';
import {deepEqual, ok} from 'node:assert/strict';
import {test} from 'node:test';
import {forward} from './mysql-delay.mjs';

test('delays fragments from arrival and drains the final bytes before EOF', async () => {
  const source = new PassThrough();
  const received = [];
  const arrival = [];
  const delay = 40;
  const fragments = [1, 2, 3, 4, 5, 6];
  const destination = new Writable({
    write(chunk, _encoding, done) {
      received.push(chunk[0]);
      arrival.push(performance.now());
      done();
    },
  });
  const finished = once(destination, 'finish');
  forward(source, destination, () => delay);
  const startedAt = performance.now();
  for (const fragment of fragments) source.write(Buffer.from([fragment]));
  source.end();

  await finished;
  deepEqual(received, fragments);
  ok(arrival[0] - startedAt >= delay - 1);
  ok(arrival.at(-1) - arrival[0] < 3 * delay);
});

test('resumes a backpressured destination without dropping or reordering data', async () => {
  const source = new PassThrough();
  const received = [];
  const destination = new Writable({
    highWaterMark: 1,
    write(chunk, _encoding, done) {
      received.push(chunk[0]);
      setImmediate(done);
    },
  });
  const finished = once(destination, 'finish');
  forward(source, destination, () => 1);
  source.write(Buffer.from([1]));
  source.write(Buffer.from([2]));
  source.end(Buffer.from([3]));
  await finished;
  deepEqual(received, [1, 2, 3]);
});
