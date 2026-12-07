import React, { useEffect, useRef, useState } from 'react';
import { ChevronDown } from 'lucide-react';
import type { UserProfile } from '../types';
import { getContrastTextColor } from '../utils/units';

interface Props {
  users: UserProfile[];
  activeUserId?: string;
  onSelect: (id: string) => void;
  weightEnabled: boolean;
  compact?: boolean;
}

export function ProfileSwitcher({ users, activeUserId, onSelect, weightEnabled, compact = false }: Props) {
  const [open, setOpen] = useState(false);
  const container = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const dropdown = users.length > 2;
  const expanded = dropdown && open && !weightEnabled;

  useEffect(() => {
    if (!dropdown || weightEnabled) setOpen(false);
  }, [dropdown, weightEnabled]);

  useEffect(() => {
    if (!expanded) return;
    const closeOutside = (event: PointerEvent) => {
      if (!container.current?.contains(event.target as Node)) setOpen(false);
    };
    document.addEventListener('pointerdown', closeOutside);
    return () => document.removeEventListener('pointerdown', closeOutside);
  }, [expanded]);

  function pill(user: UserProfile, isTrigger = false) {
    const active = user.id === activeUserId;
    const accent = user.accentColor;
    const shape = compact
      ? 'gap-1.5 px-3 py-1.5 rounded-full text-xs'
      : 'gap-2.5 px-4 py-2.5 rounded-2xl';
    const emphasis = active
      ? (compact ? '' : 'ring-2 shadow-lg')
      : 'elevated-pill opacity-70 hover:opacity-100';
    return (
      <button
        key={isTrigger ? 'profile-trigger' : user.id}
        ref={isTrigger ? trigger : undefined}
        type="button"
        aria-label={isTrigger ? `Switch profile, current profile: ${active ? user.name : 'none'}` : user.name}
        aria-expanded={isTrigger ? expanded : undefined}
        aria-pressed={isTrigger ? undefined : active}
        disabled={isTrigger && weightEnabled}
        onClick={() => {
          if (isTrigger) {
            setOpen(!open);
          } else {
            setOpen(false);
            trigger.current?.focus();
            onSelect(user.id);
          }
        }}
        className={`flex items-center max-w-full shrink-0 font-bold transition ${shape} ${emphasis}`}
        style={active ? (compact
          ? { backgroundColor: accent, color: getContrastTextColor(accent) }
          : { backgroundColor: 'var(--accent-muted)', borderColor: accent, boxShadow: '0 0 20px var(--accent-glow)' }) : undefined}
      >
        {!compact && (
          <span aria-hidden="true" className="w-9 h-9 shrink-0 rounded-full flex items-center justify-center text-sm font-black"
            style={{ backgroundColor: accent, color: getContrastTextColor(accent) }}>
            {user.name.slice(0, 1).toUpperCase()}
          </span>
        )}
        <span className={compact ? 'truncate' : 'text-base truncate'}>{isTrigger && !active ? 'Select profile' : user.name}</span>
        {isTrigger && <ChevronDown aria-hidden="true" size={16} className="shrink-0" />}
      </button>
    );
  }

  if (!dropdown) return <div className="flex items-center gap-2 overflow-x-auto py-1 px-1">{users.map(user => pill(user))}</div>;

  return (
    <div ref={container} className="relative min-w-0"
      onBlur={(event) => { if (!event.currentTarget.contains(event.relatedTarget)) setOpen(false); }}
      onKeyDown={(event) => {
        if (expanded && event.key === 'Escape') {
          setOpen(false);
          trigger.current?.focus();
        }
      }}>
      {pill(users.find(user => user.id === activeUserId) ?? users[0], true)}
      {expanded && (
        <div role="group" aria-label="Profiles" className="absolute top-full left-0 mt-2 w-max max-w-[80vw] max-h-[50vh] overflow-y-auto flex flex-col items-stretch gap-2 p-3 rounded-2xl border shadow-xl"
          style={{ backgroundColor: 'var(--bg-canvas)', backgroundImage: 'var(--bg-surface)', borderColor: 'var(--border-subtle)' }}>
          {users.map(user => pill(user))}
        </div>
      )}
    </div>
  );
}
