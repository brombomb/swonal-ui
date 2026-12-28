/** Smallest short screen side, in CSS pixels, that still gets the web kiosk at "/". Phones are narrower; the Tonal's own screen is about 810. */
const KIOSK_MIN_SHORT_SIDE = 600;

export interface LandingDevice {
  screenWidth: number;
  screenHeight: number;
  maxTouchPoints: number;
}

/**
 * The path to show for the path that was opened. A phone that opens the bare address goes to the
 * Companion; "/kiosk" and every other path stay as asked. Uses the screen's short side, not the
 * window, so rotating the phone or resizing a desktop window changes nothing.
 */
export function landingPath(pathname: string, device: LandingDevice): string {
  const shortSide = Math.min(device.screenWidth, device.screenHeight);
  // 0: a web view that doesn't know its screen yet. That is no phone.
  const isPhone = device.maxTouchPoints > 0 && shortSide > 0 && shortSide < KIOSK_MIN_SHORT_SIDE;
  return pathname === '/' && isPhone ? '/companion' : pathname;
}

/** Reads the opened path once, and puts the Companion's address in the bar (and so in a bookmark) when a phone lands there. */
export function openingPathname(): string {
  const { pathname, search, hash } = window.location;
  const target = landingPath(pathname, {
    screenWidth: window.screen.width,
    screenHeight: window.screen.height,
    maxTouchPoints: navigator.maxTouchPoints,
  });
  if (target !== pathname) window.history.replaceState(window.history.state, '', target + search + hash);
  return target;
}
