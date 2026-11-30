// Replay raw ChessQ FEN-order probabilities through pinned MIT recorder v0.4.2.
// Usage: node scripts/recorder-parity.mjs /path/to/recorder input.tsv output.tsv
import { readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { execFileSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';
const [upstream, input, output] = process.argv.slice(2);
const commit = execFileSync('git', ['-C', upstream, 'rev-parse', 'HEAD'], { encoding: 'utf8' }).trim();
if (commit !== '4e56faa778a42789f018a70f4e152c3aadb58267') throw new Error('Expected recorder v0.4.2 commit');
const load = path => import(pathToFileURL(resolve(upstream, 'dist', path)).href);
const { BeamTracker } = await load('vision/beamTracker.js');
const { toUpdate } = await load('vision/model.js');
const { newGame, makeUpdatePayload } = await load('game.js');
const tracker = new BeamTracker();
let game = newGame();
let shown = '';
let firstTime;
const rows = readFileSync(input, 'utf8').trim().split('\n').map(line => {
  const [time, values] = line.split('\t');
  firstTime ??= Number(time);
  const now = Number(time) - firstTime;
  const probabilities = Float32Array.from(values.split(',').map(Number));
  if (probabilities.length !== 832) throw new Error('Expected 64x13 probabilities');
  const result = tracker.update(toUpdate(probabilities), now, game);
  if (result) {
    game = { ...game, ...makeUpdatePayload(result.board) };
    shown = result.board.history.map(move => move.san).join(' ');
  }
  return `${now}\t${values}\t${shown}`;
});
writeFileSync(output, rows.join('\n') + '\n');
console.log(`${rows.length} frames; final upstream SAN: ${shown}`);
