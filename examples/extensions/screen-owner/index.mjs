// SPDX-License-Identifier: Apache-2.0
// One input -> one verdict: may the agent act, and on which display?
// Input (all optional): {displayId?: number, package?: string, personApp?: string}
// `personApp` is the app the caller saw on display 0; no registered method reports it.
const fail = error => ({code: error.code, message: error.message, retryable: error.retryable});

export async function run(client, input = {}) {
  const result = {extension: 'screen-owner', generatedAt: new Date().toISOString(), input, observations: {}, errors: {}};
  const method = 'displays.status';
  try { result.observations[method] = await client.call(method); }
  catch (error) { result.errors[method] = fail(error); }
  Object.assign(result, decide(result.observations['displays.status'], input, result.errors['displays.status']));
  return result;
}

export function decide(displays, {displayId, package: pkg, personApp} = {}, error) {
  const unknown = why => ({verdict: 'unknown', displayId: null, why});
  if (error) return unknown(`Cannot read displays: ${error.code ?? 'ERROR'} ${error.message ?? ''}`.trim());
  const ids = displays?.displayIds;
  if (!Array.isArray(ids) || !ids.includes(0)) return unknown('displays.status did not list display 0, so the person\'s screen is unknown.');
  const person = personApp ? ` (showing ${personApp})` : '';
  const wait = why => ({verdict: 'wait', displayId: 0, why});
  if (displayId === 0) return wait(`Display 0 is the person's screen${person}. Agent input there would take their focus.`);
  if (displayId !== undefined && !ids.includes(displayId)) {
    return unknown(`Display ${displayId} does not exist. Listed displays: ${ids.join(', ')}.`);
  }
  if (pkg && personApp === pkg) return wait(`${pkg} is already on display 0. Moving it would take the screen from the person.`);
  const agent = displays.background;
  const agentId = agent?.displayId;
  const agentAvailable = agent?.active === true && Number.isInteger(agentId) && agentId > 0 && ids.includes(agentId);
  if (displayId !== undefined && (!agentAvailable || displayId !== agentId)) {
    return unknown(`Display ${displayId} is not the active agent display.`);
  }
  if (agentAvailable) return {verdict: 'act', displayId: agentId, why: `Agent display ${agentId} is active; display 0 stays with the person${person}.`};
  return wait(`No active agent display is available${person}. Create an agent display first.`);
}
