import { ArrowLeft, ChevronLeft, ChevronRight, SlidersHorizontal } from 'lucide-react';
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { filters, goalRows, initial, searchPrograms, tags, type Filters } from '../utils/companionLibrary';
import type { Reference } from './TrainingPrograms';
import './CompanionLibrary.css';

function Card({ p, open }: { p: Reference; open: (p: Reference) => void }) {
  return (
    <button className="pl-card" onClick={() => open(p)}>
      <strong>
        {p.name}
        <ChevronRight aria-hidden />
      </strong>
      <span>
        {p.weeks} {p.weeks === 1 ? 'week' : 'weeks'} ・ {p.workoutsPerWeek}/wk
      </span>
      <span>
        {[p.level, p.maxSeconds ? 'Up to ' + Math.ceil(p.maxSeconds / 60) + ' min' : '']
          .filter(Boolean)
          .join(' · ')}
      </span>
    </button>
  );
}
function GoalRow({
  title,
  items,
  open,
  view,
}: {
  title: string;
  items: Reference[];
  open: (p: Reference) => void;
  view: () => void;
}) {
  const row = useRef<HTMLDivElement>(null);
  function move(direction: number) {
    const el = row.current;
    if (el) el.scrollBy({ left: direction * el.clientWidth * 0.85, behavior: 'smooth' });
  }
  return (
    <section className="pl-section">
      <div className="pl-line">
        <h3>{title}</h3>
        {items.length > 3 && (
          <>
            <button className="pl-arrow" aria-label={'Previous ' + title} onClick={() => move(-1)}>
              <ChevronLeft />
            </button>
            <button className="pl-arrow" aria-label={'Next ' + title} onClick={() => move(1)}>
              <ChevronRight />
            </button>
          </>
        )}
        <button className="pl-link" aria-label={'View all ' + title} onClick={view}>
          View all <ChevronRight />
        </button>
      </div>
      <div className="pl-track" ref={row}>
        {items.slice(0, 12).map((p) => (
          <Card key={p.id} p={p} open={open} />
        ))}
        {items.length > 12 && (
          <button className="pl-link" onClick={view}>
            View all {items.length}
            <ChevronRight />
          </button>
        )}
      </div>
    </section>
  );
}
export function CompanionLibrary({
  library,
  programs,
  filtersValue: f,
  update,
  offline,
  order,
  setOrder,
  onExit,
  onOpen,
  renderDetail,
}: {
  library: Reference[];
  programs: Reference[];
  filtersValue: Filters;
  update: (values: Filters) => void;
  offline: string | null;
  order: string;
  setOrder: (order: string) => void;
  onExit: (target: 'mine' | 'close' | 'workouts' | 'create') => void;
  onOpen: (id: string) => void;
  renderDetail: (p: Reference) => ReactNode;
}) {
  const searchBox = useRef<HTMLInputElement>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  const results = useRef<HTMLDivElement>(null);
  const [query, search] = useState('');
  const [letter, jump] = useState('');
  const [more, expand] = useState(false);
  const [group, view] = useState('');
  const [page, setPage] = useState(0);
  const [selected, select] = useState<Reference>();
  const [movements, index] = useState<Record<string, string>>({});
  useEffect(() => {
    const el = dialog.current!;
    el.showModal();
    const controller = new AbortController();
    fetch('/api/program-library/movements', { signal: controller.signal })
      .then(async (r) => {
        if (!r.ok) return;
        const data = await r.json();
        if (!controller.signal.aborted && data && typeof data === 'object' && !Array.isArray(data))
          index(data);
      })
      .catch(() => {
        /* Older hosts still support text and goal search. */
      });
    return () => {
      controller.abort();
      el.close();
    };
  }, []);
  useEffect(() => {
    setPage(0);
    results.current?.scrollTo(0, 0);
    dialog.current?.scrollTo(0, 0);
  }, [f, query, letter, group, order]);
  const { options, letters } = useMemo(() => {
    const unique = (values: string[]) =>
      [...new Set(values.filter(Boolean))].sort((a, b) => a.localeCompare(b, 'en', { numeric: true }));
    const options = {
      Level: unique(library.map((p) => p.level || '')),
      Length: unique(library.map((p) => String(p.weeks))),
      'Days/week': unique(library.map((p) => String(p.workoutsPerWeek))),
      Goal: unique(library.flatMap((p) => tags(p.goals))),
      'Training type': unique(library.map((p) => p.trainingType || '')),
      'Max time': ['20', '30', '45', '60'],
      'Body area': unique(library.flatMap((p) => tags(p.regions))),
      'Exclude gear': ['StraightBar', 'Rope', 'Bench', 'Roller', 'AnkleStraps'],
    };
    return { options, letters: unique(library.map(initial)) };
  }, [library]);
  function label(k: keyof Filters, v: string) {
    if (k === 'Length') return v + (v === '1' ? ' wk' : ' wks');
    if (k === 'Days/week') return v + '/wk';
    if (k === 'Max time') return '≤ ' + v + ' min';
    if (k === 'Exclude gear')
      return 'No ' + (v === 'StraightBar' ? 'bar' : v === 'AnkleStraps' ? 'straps' : v.toLowerCase());
    return v;
  }
  const matches = searchPrograms(programs, f, query, letter, movements);
  const rows = goalRows(matches);
  const browse = !query.trim() && !letter && !group && !f.Goal && order === 'All';
  const items =
    group && group !== 'All programs' ? (rows.find(([name]) => name === group)?.[1] ?? []) : matches;
  const count = items.length + (items.length === 1 ? ' program' : ' programs');
  const active = filters.slice(3).filter((k) => f[k]).length;
  const size = 30;
  const current = Math.min(page, Math.max(0, Math.ceil(items.length / size) - 1));
  function open(p: Reference) {
    dialog.current?.scrollTo(0, 0);
    select(p);
    onOpen(p.id);
  }
  function back() {
    if (selected) select(undefined);
    else if (group) view('');
    else onExit('close');
  }
  return (
    <dialog
      className="pl"
      ref={dialog}
      aria-label="Program library"
      onClickCapture={(e) => {
        if (e.target !== searchBox.current) searchBox.current?.blur();
      }}
      onCancel={(e) => {
        e.preventDefault();
        searchBox.current?.blur();
        back();
      }}
    >
      {offline && <p role="status">{offline}</p>}
      {selected && (
        <div className="pl-detail">
          <div className="pl-line">
            <button onClick={back}>
              <ArrowLeft size={18} /> Library
            </button>
            <h2>{selected.name}</h2>
            <button onClick={() => onExit('close')}>Close</button>
          </div>
          {renderDetail(selected)}
        </div>
      )}
      <div className="pl-shell" hidden={!!selected}>
        <header>
          <div className="pl-head">
            <button onClick={() => onExit('mine')}>
              <ArrowLeft size={16} />
              My programs
            </button>
            <h2>Program library</h2>
            <button onClick={() => onExit('workouts')}>Workouts</button>
            <button onClick={() => onExit('create')}>Create Your Own</button>
            <button onClick={() => onExit('close')}>Close</button>
          </div>
          <div className="pl-search">
            <div className="pl-query">
              <input
                ref={searchBox}
                type="search"
                enterKeyHint="search"
                onKeyDown={(e) => {
                  if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                    e.preventDefault();
                    e.currentTarget.blur();
                  }
                }}
                aria-label="Search by program, exercise or goal"
                placeholder="Search by program, exercise or goal"
                value={query}
                onChange={(e) => {
                  search(e.target.value);
                  view('');
                }}
              />
              <button type="button" onClick={(e) => e.currentTarget.blur()}>
                Done
              </button>
            </div>
            <select
              aria-label="A–Z"
              value={letter}
              onChange={(e) => {
                jump(e.target.value);
                view('');
              }}
            >
              <option value="">A–Z</option>
              {letters.map((v) => (
                <option key={v}>{v}</option>
              ))}
            </select>
            <button
              onClick={() => {
                search('');
                update({});
                setOrder('All');
                jump('');
                view('');
                expand(false);
              }}
            >
              Reset
            </button>
          </div>
          <div className="pl-tabs">
            {['All', 'Recommended', 'Favorites', 'Recent'].map((tab) => (
              <button
                key={tab}
                aria-pressed={order === tab}
                onClick={() => {
                  setOrder(tab);
                  view('');
                }}
              >
                {tab}
              </button>
            ))}
          </div>
          <div className="pl-filters">
            {filters.slice(0, more ? 8 : 3).map((k) => (
              <select
                key={k}
                aria-label={k}
                value={f[k] || ''}
                data-active={!!f[k]}
                onChange={(e) => {
                  update({ [k]: e.target.value });
                  view('');
                }}
              >
                <option value="">{k}</option>
                {options[k].map((v) => (
                  <option key={v} value={v}>
                    {label(k, v)}
                  </option>
                ))}
              </select>
            ))}
            <button aria-expanded={more} onClick={() => expand(!more)}>
              <SlidersHorizontal size={16} />
              All filters{active ? ' (' + active + ')' : ''}
            </button>
          </div>
        </header>
        <div className="pl-results" ref={results}>
          <div className="pl-line">
            {group && (
              <button aria-label="Back to goals" onClick={() => view('')}>
                <ArrowLeft />
              </button>
            )}
            <h2>{browse ? 'Browse by goal' : group || f.Goal || (order === 'All' ? 'Results' : order)}</h2>
            {browse ? (
              <button className="pl-count" onClick={() => view('All programs')}>
                {count}
              </button>
            ) : (
              <span aria-live="polite">{count}</span>
            )}
          </div>
          {!items.length ? (
            <p>No programs match. Try another tab or reset your filters.</p>
          ) : browse ? (
            rows.map(([title, plans]) => (
              <GoalRow key={title} title={title} items={plans} open={open} view={() => view(title)} />
            ))
          ) : (
            <>
              <div className="pl-grid">
                {items.slice(current * size, (current + 1) * size).map((p) => (
                  <Card key={p.id} p={p} open={open} />
                ))}
              </div>
              {items.length > size && (
                <div className="pl-pages">
                  {[-1, 1].map((step) => (
                    <button
                      key={step}
                      disabled={current + step < 0 || (current + step) * size >= items.length}
                      onClick={() => {
                        setPage(current + step);
                        results.current?.scrollTo(0, 0);
                        dialog.current?.scrollTo(0, 0);
                      }}
                    >
                      {step < 0 ? 'Previous' : 'Next'}
                    </button>
                  ))}
                </div>
              )}
            </>
          )}
        </div>
      </div>
    </dialog>
  );
}
