/** What the safety cutout banner says for the daemon's safety_event. Same rules as the kiosk's `model/SafetyCutoutText.kt`. */
export function safetyCutoutText(event: { reason: string; delta?: number; profileMode?: string }): {
  title: string;
  body: string;
} {
  // The motor board let go by itself: said in plain words, not as the reason code
  if (event.reason === 'MOTOR_BOARD_WEIGHT_OFF') {
    return {
      title: 'The motor turned the weight off',
      body: event.profileMode?.toLowerCase().includes('burnout')
        ? 'In Burnout, this happens when the handles nearly stop near the bottom of a rep. Let the cable in, then turn the weight on again.'
        : 'It let go by itself. Let the cable in, then turn the weight on again.',
    };
  }
  const delta = event.delta !== undefined ? ` (Bar cable imbalance Δ ${event.delta})` : '';
  return {
    title: `SAFETY CUTOUT TRIGGERED: ${event.reason}`,
    body: `Resistance safely disabled${delta}. Level the bar before re-engaging weight.`,
  };
}
