import { useEffect, useState } from 'react';
import type { UserProfile } from '../types';
import { getContrastTextColor } from '../utils/units';

export function TrainingProfiles({ users, active, connected, choose, home, wake = true }: {
  users: UserProfile[]; active: string; connected: boolean; choose: (id: string) => void;
  home: () => void; wake?: boolean;
}) {
  const [now, setNow] = useState(() => new Date());
  const [requested, request] = useState('');
  useEffect(() => {
    const timer = setInterval(() => setNow(new Date()), 10000);
    return () => clearInterval(timer);
  }, []);
  useEffect(() => {
    if (requested && requested === active) home();
  }, [active, requested, home]);

  return <section className="text-center mx-auto max-w-5xl py-8" aria-label="Training profiles">
    {wake ? <>
      <strong className="text-3xl md:text-5xl italic border-b-4 border-[var(--accent-primary)]">Swonal</strong>
      <div className="text-7xl md:text-[132px] leading-none font-bold mt-12 md:mt-20">
        {now.toLocaleTimeString(undefined,{hour:'numeric',minute:'2-digit'})}
      </div>
      <div className="text-sm md:text-3xl uppercase tracking-widest mt-3 opacity-75">
        {now.toLocaleDateString(undefined,{weekday:'long',month:'long',day:'numeric'})}
      </div>
    </> : <button className="text-2xl font-bold py-4 block" onClick={home}>‹ Home</button>}
    <h1 id="library-dialog-title" className="text-3xl md:text-6xl font-black my-10 md:my-20">{wake ? 'Who’s training?' : 'Switch profile'}</h1>
    <div className="flex flex-wrap justify-center gap-5 md:gap-12">
      {users.map(user => {
        const color = user.accentColor || '#00e7ef';
        return <button key={user.id} type="button" className="w-32 md:w-64 text-xl md:text-4xl font-bold break-words"
          disabled={!connected && active !== user.id}
          onClick={() => {
            if (user.id === active && !requested) { home(); return; }
            request(user.id);
            choose(user.id);
          }}>
          <span aria-hidden="true" className="rounded-full flex items-center justify-center w-full aspect-square text-6xl md:text-9xl mb-4"
            style={{backgroundColor:color,color:getContrastTextColor(color)}}>{user.name.trim().slice(0,1).toUpperCase()}</span>
          {user.name}
        </button>;
      })}
    </div>
    {!connected && <p role="status" className="mt-6">Reconnect to switch profiles.</p>}
  </section>;
}
