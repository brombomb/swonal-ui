/** Only the Remote dial owns a delayed engagement. A second pointer cannot orphan the first timer. */
export function createEngageHold(showHolding: (holding: boolean) => void) {
  let timer: ReturnType<typeof setTimeout> | undefined;
  function cancel() {
    if (timer === undefined) return;
    clearTimeout(timer);
    timer = undefined;
    showHolding(false);
  }
  function begin(engage: () => void) {
    if (timer !== undefined) return;
    showHolding(true);
    timer = setTimeout(() => {
      timer = undefined;
      showHolding(false);
      engage();
    }, 450);
  }
  return { begin, cancel };
}
