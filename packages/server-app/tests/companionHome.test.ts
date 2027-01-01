import { expect, it } from 'vitest';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { CompanionHome } from '../src/client/src/components/CompanionHome';

const home = (syncHub: boolean, programs: boolean, ongoing = false) =>
  renderToStaticMarkup(createElement(CompanionHome, { name: 'Alex', syncHub, programs, ongoing, open: () => {} }));

it('keeps planning independent from live trainer controls', () => {
  const hub = home(true, true);
  expect(hub).not.toContain('Free Lift');
  expect(hub).toContain('Programs');
  expect(hub).toContain('Workouts');
  expect(hub).toContain('Saved routines');
  expect(hub).toContain('Progress');
});
it('keeps remote and routines usable without a program catalog', () => {
  const phone = home(false, false);
  expect(phone).toContain('Free Lift');
  expect(phone).toContain('Saved routines');
  expect(phone).not.toContain('Programs');
  expect(home(false, true, true)).toContain('Return to training');
});
