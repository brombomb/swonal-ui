import type { PersonalRecord, WorkoutSession } from '../types';

export interface LifterHistory {
  userId: string;
  records: PersonalRecord[];
  sessions: WorkoutSession[];
}

export const emptyHistory: LifterHistory = { userId: '', records: [], sessions: [] };

// The local picker can lead the server's active profile. Clear on selection and
// make every in-flight read obsolete, even on a quick A → B → A round trip.
export function createLifterHistory(publish: (history: LifterHistory) => void) {
  let owner = '';
  let current = emptyHistory;
  let request = 0;
  let selection = 0;
  return {
    choose(userId: string) {
      owner = userId;
      selection++;
      current = emptyHistory;
      publish(current);
    },
    async refresh(userId: string) {
      if (!userId || (owner && userId !== owner)) return;
      const selected = selection;
      const token = ++request;
      const id = encodeURIComponent(userId);
      const [records, sessions] = await Promise.all([
        readRows<PersonalRecord>(`/api/prs/${id}`, userId),
        readRows<WorkoutSession>(`/api/sessions?userId=${id}`, userId),
      ]);
      if (selected !== selection) return;
      if (token === request) {
        const previous = current.userId === userId ? current : emptyHistory;
        current = { userId, records: records ?? previous.records, sessions: sessions ?? previous.sessions };
        publish(current);
      }
      // The initiating switch also needs its own result for a legacy AUTO
      // step, even if a second read for that same profile started meanwhile.
      return records;
    },
  };
}

export async function readRows<T extends { userId: string }>(url: string, userId: string): Promise<T[] | undefined> {
  try {
    const response = await fetch(url);
    if (!response.ok) return;
    const rows = await response.json();
    if (Array.isArray(rows)) return rows.filter(row => row?.userId === userId);
  } catch {
    // No history is preferable to suggesting another lifter's load.
  }
}
