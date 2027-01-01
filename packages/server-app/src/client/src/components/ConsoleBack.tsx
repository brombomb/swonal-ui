import type { ComponentPropsWithoutRef } from 'react';
import { ChevronLeft } from 'lucide-react';

export function scrollConsoleToTop(element: HTMLElement | null) {
  element?.closest('dialog, .companion-scroll-area')?.scrollTo(0, 0);
}

export function ConsoleBack({ children, ...props }: ComponentPropsWithoutRef<'button'>) {
  return <button {...props} type="button" className="console-back">
    <ChevronLeft aria-hidden="true" strokeWidth={1.7}/>{children}
  </button>;
}
