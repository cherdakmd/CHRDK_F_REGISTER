// DOM/timer fixture for the visual mock only; not a Minecraft integration test.
const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const html = fs.readFileSync(__dirname + '/index.html', 'utf8');
const match = html.match(/<script>([\s\S]*?)<\/script>/);
assert.ok(match);
class Node {
  constructor() { this.children = []; this.textContent = ''; this.disabled = false; }
  append(...items) { this.children.push(...items); }
  replaceChildren(...items) { this.children = items; }
  addEventListener(name, callback) { if (name === 'click') this.click = callback; }
}
const nodes = Object.fromEntries(['#reel','#open','#result','#count','#chance'].map(id => [id, new Node()]));
const document = { querySelector: id => nodes[id], createElement: () => new Node() };
const jobs = [], math = Object.create(Math); math.random = () => 0;
vm.runInNewContext(match[1], { document, Math: math, setTimeout: fn => jobs.push(fn) });
assert.equal(nodes['#reel'].children.length, 7);
nodes['#open'].click(); assert.equal(nodes['#open'].disabled, true);
let frames = 1;
while (jobs.length) { jobs.shift()(); frames++; }
assert.equal(frames, 40);
assert.equal(nodes['#open'].disabled, false);
assert.equal(nodes['#count'].textContent, 1);
assert.equal(nodes['#chance'].textContent, '54,5%');
assert.equal(nodes['#reel'].children[3].children[1].textContent, 'Проклятие');
assert.match(nodes['#result'].textContent, /Проклятие/);
console.log('Preview: 40 frames, frozen mock result at pointer, disabled during spin, odds updated');
