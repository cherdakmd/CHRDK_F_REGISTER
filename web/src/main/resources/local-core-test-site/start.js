'use strict';
// Only installed by the opt-in loopback/TLS test listener. Never use real accounts.
if (location.protocol === 'https:' && location.pathname === '/local-test-forum') {
  window.CHRDKPrivateForumStage.start(window.fetch.bind(window));
}
