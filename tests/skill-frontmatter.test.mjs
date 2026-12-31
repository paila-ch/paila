import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';

const SKILLS_DIR = new URL('../skills/', import.meta.url);

// Strict YAML loaders drop a skill whose plain (unquoted) value contains ": " or " #".
function headerProblem(text) {
  const block = text.match(/^---\r?\n([\s\S]*?)\r?\n---/);
  if (!block) return 'no frontmatter block';
  const line = block[1].match(/^description:[ \t]*(.+)$/m);
  if (!line) return 'no description';
  const value = line[1].trim();
  if (/^"(?:[^"\\]|\\.)*"$/.test(value) || /^'(?:[^']|'')*'$/.test(value)) return null;
  return /^["'>|&*!%@`{[]|:(\s|$)|\s#/.test(value) ? 'description needs quotes' : null;
}

test('every skill header has a description strict YAML loaders accept', () => {
  const names = fs.readdirSync(SKILLS_DIR).filter((n) => fs.existsSync(new URL(`${n}/SKILL.md`, SKILLS_DIR)));
  assert.ok(names.length > 0);
  for (const name of names) {
    assert.equal(headerProblem(fs.readFileSync(new URL(`${name}/SKILL.md`, SKILLS_DIR), 'utf8')), null, name);
  }
});

test('an unquoted colon in the description is reported', () => {
  assert.equal(headerProblem('---\nname: x\ndescription: Helper: timers\n---\n'), 'description needs quotes');
  assert.equal(headerProblem('---\nname: x\ndescription: "Helper: timers"\n---\n'), null);
});
