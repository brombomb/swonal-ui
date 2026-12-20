document.addEventListener('swonal-readiness-request', async event => {
  const id = Number(event.detail);
  if (!Number.isSafeInteger(id) || id < 1) return;
  let data;
  try {
    const result = await browser.runtime.sendNativeMessage('muscleReadiness', 'readiness');
    data = JSON.parse(result);
  } catch {
    // The session delegate rejects reads after the History page closes or locks.
  }
  document.dispatchEvent(new CustomEvent('swonal-readiness-response', {
    detail: JSON.stringify({ id, data }),
  }));
});
