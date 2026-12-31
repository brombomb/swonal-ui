import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { COACH_SCRIPT_GUIDE } from '../src/server/mcp/coachScriptGuide';
import { WorkoutBlockSchema } from '../src/server/mcp/mcpServer';

const root = path.resolve(__dirname, '../../..');
const read = (file: string) => fs.readFileSync(path.join(root, file), 'utf8').replace(/\r\n/g, '\n');
const doc = read('docs/COACH_SCRIPT_GUIDE.md');
const blocks = JSON.parse(/```json\n([\s\S]*?)\n```/.exec(doc)![1]).map((b: unknown) => WorkoutBlockSchema.parse(b));

describe('coach script guide', () => {
  it('is the same for agents as in the docs', () => {
    // After editing the page: node packages/server-app/scripts/coach-script-guide.mjs
    expect(COACH_SCRIPT_GUIDE).toBe(doc);
  });

  it('has an example with real exercises that keeps to its own rules', () => {
    const catalog = JSON.stringify(JSON.parse(read('packages/catalog/exercises.json')));
    const limits = { setup: 150, go: 90, feel: 60, next: 75 };
    const day = blocks[0].coachDays[0];
    const said: string[] = [...day.intro, day.spareFact, ...day.finish];
    expect(day.spareFact.length).toBeLessThanOrEqual(220);
    for (const item of blocks.flatMap((b: { items: unknown[] }) => b.items) as any[]) {
      expect(catalog).toContain(item.exerciseId);
      expect(item.coach).toHaveLength(item.sets);
      for (const lines of item.coach) {
        for (const [field, max] of Object.entries(limits)) {
          if (!lines[field]) continue;
          expect(lines[field].length, lines[field]).toBeLessThanOrEqual(max);
          said.push(lines[field]);
        }
        if (lines.next) expect(lines.next).toMatch(/^Two more/);
      }
    }
    for (const line of said) {
      expect(line).not.toMatch(/\d|\bpounds?\b|weight o(n|ff)\b|\b(morning|afternoon|evening|tonight)\b/i);
    }
  });
});
