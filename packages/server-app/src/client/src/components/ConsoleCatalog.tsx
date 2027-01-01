import { ConsoleBack } from './ConsoleBack';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { ChevronRight, Clock, Dumbbell, Heart, LayoutGrid, List, Search, SlidersHorizontal, X, ChartNoAxesColumnIncreasing, Activity } from 'lucide-react';
import { filters, searchPrograms, tags, type Filters } from '../utils/companionLibrary';
import type { Reference } from './TrainingPrograms';
import './consoleCatalog.css';

interface CatalogProps {
  status: 'loading' | 'ready' | 'error';
  retry: () => void;
  library: Reference[];
  programs: Reference[];
  order: string;
  setOrder: (order:string)=>void;
  stars: string[];
  shelf: (field:'stars'|'recent',id:string)=>void;
  filtersValue: Filters;
  update: (value:Filters)=>void;
  notice?: string|null;
  backHome?: () => void;
  exit: (to:'mine'|'workouts'|'create'|'close')=>void;
  detail: (program:Reference)=>ReactNode;
}

function GoalIcon({goal}:{goal:string}) {
  if (goal==='Get Lean') return <svg viewBox="0 0 30 30" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden>
    <path d="M5 2Q10 9 5 17Q2 22 4 28M25 2Q20 9 25 17Q28 22 26 28M5 17L15 21L25 17M15 21V26M15 11V13"/>
  </svg>;
  if (goal==='Strength') return <Dumbbell style={{transform:'rotate(45deg)'}}/>;
  return goal==='Build Muscle' ? <Dumbbell style={{transform:'rotate(45deg)'}}/> : <Activity/>;
}

function Card({p,starred,open,star}:{p:Reference;starred:boolean;open:()=>void;star:()=>void}) {
  const goal = tags(p.goals)[0] || p.trainingType || 'Training';
  return <div className="catalog-card">
    <button className="catalog-open" onClick={open}>
      <span className="catalog-topic"><GoalIcon goal={goal}/>{goal}</span>
      <strong title={p.name}>{p.name}</strong>
      <span className="catalog-stats">
        <span><b>{p.weeks} {p.weeks===1?'week':'weeks'}</b><br/>{p.workoutsPerWeek} days/wk</span>
        <span><b>{p.workouts}</b> {p.workouts===1?'workout':'workouts'}</span>
      </span>
      <span className="catalog-foot">
        <span><Clock/>{p.maxSeconds ? 'Up to '+Math.ceil(p.maxSeconds/60)+' min' : 'Time varies'}</span>
        <span><ChartNoAxesColumnIncreasing/>{p.level || 'All levels'}</span><ChevronRight/>
      </span>
    </button>
    <button className="catalog-heart" aria-label={'Favorite '+p.name} aria-pressed={starred} onClick={star}>
      <Heart fill={starred?'currentColor':'none'}/>
    </button>
  </div>;
}

export function ConsoleCatalog({status,retry,library,programs,order,setOrder,stars,shelf,filtersValue:f,update,notice,backHome,exit,detail}:CatalogProps) {
  const [query,search] = useState('');
  const [sort,sortBy] = useState('');
  const [list,setList] = useState(false);
  const [more,expand] = useState(false);
  const [selected,select] = useState<string>();
  const [movements,index] = useState<Record<string,string>>({});
  const results = useRef<HTMLDivElement>(null);
  const current = library.find(p=>p.id===selected);
  useEffect(()=>{
    const controller = new AbortController();
    fetch('/api/program-library/movements',{signal:controller.signal})
      .then(r=>r.ok?r.json():null).then(data=>{
        if (!controller.signal.aborted && data && typeof data==='object' && !Array.isArray(data)) index(data);
      }).catch(()=>{/* Older hosts support program and goal search. */});
    return ()=>controller.abort();
  },[]);
  const unique = (items:string[])=>[...new Set(items.filter(Boolean))].sort((a,b)=>a.localeCompare(b,'en',{numeric:true}));
  const options = {
    Level: unique(library.map(p=>p.level||'')),
    Length: unique(library.map(p=>String(p.weeks))),
    'Days/week': unique(library.map(p=>String(p.workoutsPerWeek))),
    Goal: unique(library.flatMap(p=>tags(p.goals))),
    'Training type': unique(library.map(p=>p.trainingType||'')),
    'Max time':['20','30','45','60'],
    'Body area':unique(library.flatMap(p=>tags(p.regions))),
    'Exclude gear':['StraightBar','Rope','Bench','Roller','AnkleStraps'],
  };
  const items = searchPrograms(programs,f,query,'',movements);
  if (sort) items.sort((a,b)=>sort==='Length' ? a.weeks-b.weeks :
    a.name.localeCompare(b.name,'en')*(sort==='Name Z–A'?-1:1));
  function top() { if(results.current) results.current.scrollTop=0; }
  function filter(key:keyof Filters) {
    return <select key={key} aria-label={key} value={f[key]||''} data-active={!!f[key]}
      onChange={e=>{update({[key]:e.target.value});top();}}>
      <option value="">{key}</option>
      {options[key].map(v=><option value={v} key={v}>{v}{key==='Length'?' weeks':key==='Days/week'?'/wk':key==='Max time'?' min':''}</option>)}
    </select>;
  }
  const preferred = ['Build Muscle','Get Lean','Strength'];
  const strengthType = !options.Goal.includes('Strength') && options['Training type'].includes('Strength');
  const goals = [...new Set([...preferred.filter(g=>options.Goal.includes(g) || (strengthType && g==='Strength')),...options.Goal])];
  const strengthActive = strengthType && f['Training type']==='Strength';
  function chooseGoal(goal:string) {
    if (strengthType && goal==='Strength') update({Goal:'','Training type':'Strength'});
    else update(strengthActive ? {Goal:goal,'Training type':''} : {Goal:goal});
    top();
  }
  return <>
    {current && <section className="console-page program-detail"><ConsoleBack data-program-back onClick={()=>select(undefined)}>Program library</ConsoleBack>
      <h1>{current.name}</h1>
      <div className="program-facts">{current.weeks} weeks · {current.workoutsPerWeek} days/week · {current.workouts} workouts · {current.level}</div>
      {detail(current)}</section>}
    <section className="console-catalog" hidden={!!current}>
      <div className="catalog-head">
        <ConsoleBack data-program-back={!current||undefined} onClick={backHome ?? (()=>exit('mine'))}>
          {backHome ? 'Home' : 'My programs'}
        </ConsoleBack>
        <h1>Program library</h1>
        {backHome && <button onClick={()=>exit('mine')}>My programs</button>}
        <button onClick={()=>exit('workouts')}>Workouts</button>
        <button className="catalog-create" onClick={()=>exit('create')}>+ Create</button>
        <button aria-label="Close" onClick={()=>exit('close')}><X/></button>
      </div>
      <label className="catalog-search"><Search/><input type="search" placeholder="Search programs, exercises or goals"
        aria-label="Search programs, exercises or goals" value={query} onChange={e=>{search(e.target.value);top();}}/></label>
      <div className="catalog-tabs">{['All','Recommended','Favorites','Recent'].map(t=>
        <button key={t} aria-pressed={t===order} onClick={()=>{setOrder(t);sortBy('');top();}}>{t}</button>)}</div>
      <div className="catalog-label">GOAL</div>
      <div className="catalog-goals">{['',...goals].map(g=><button key={g} aria-pressed={!!g && (f.Goal===g || (strengthActive && g==='Strength'))}
        onClick={()=>chooseGoal(g)}>{g && <GoalIcon goal={g}/>}{g||'All goals'}</button>)}</div>
      <div className="catalog-filters">{filters.slice(0,3).map(filter)}
        <button aria-expanded={more} onClick={()=>expand(!more)}><SlidersHorizontal/>All filters</button>
        {more && <>{filters.slice(4).map(filter)}<button onClick={()=>{update({});search('');sortBy('');setOrder('All');expand(false);top();}}>Reset</button></>}
      </div>
      {notice && <div role="status">{notice}</div>}
      <div className="catalog-summary">
        <h2 aria-live="polite">{status==='ready' ? items.length + (items.length===1?' program':' programs') : 'Programs'}</h2>
        <select aria-label="Sort programs" value={sort} onChange={e=>{sortBy(e.target.value);top();}}>
          <option value="">{order==='Recent'?'Recent':order==='Recommended'?'Best match':'Default'}</option>
          {['Name A–Z','Name Z–A','Length'].map(s=><option key={s}>{s}</option>)}
        </select><i/>
        <select aria-label="Jump to result" value="" onChange={e=>{
          const el=results.current?.children[Number(e.target.value)] as HTMLElement|undefined;
          if(el) el.scrollIntoView({block:'start'});
        }}><option value="">Jump to</option>{items.map((p,i)=>i%10===0 && <option key={p.id} value={i}>{i+1} · {p.name}</option>)}</select>
        <i/><div><button onClick={()=>setList(true)} aria-label="List view" aria-pressed={list}><List/></button>
          <button onClick={()=>setList(false)} aria-label="Grid view" aria-pressed={!list}><LayoutGrid/></button></div>
      </div>
      <div ref={results} className="catalog-results" data-list={list}>
        {items.map(p=><Card key={p.id} p={p} starred={stars.includes(p.id)} star={()=>shelf('stars',p.id)}
          open={()=>{results.current?.closest('.library-content')?.scrollTo(0,0);select(p.id);shelf('recent',p.id);}}/>)}
        {status==='loading' && <p role="status">Loading programs…</p>}
        {status==='error' && <div role="alert">Could not load the program library.
          <button onClick={retry}>Retry catalog</button></div>}
        {status==='ready' && !items.length && <div>No matching programs. Try another tab or reset All filters.</div>}
      </div>
    </section>
  </>;
}
