// What the owner reads on Telegram about a PAILA update: by default only what
// changed and the result of the security check, in plain words.
import { describeSecurityIssue } from './security-check.mjs';

const TEXTS = {
  en: {
    installed: '✅ PAILA was updated.',
    testsFailed: '⚠️ A PAILA update was not installed because its tests failed. PAILA keeps running as before.',
    security: '🛑 A PAILA update was stopped by the security check. PAILA keeps running as before.',
    reject: '🛑 A PAILA update was not installed. PAILA keeps running as before.',
    defer: '⏸️ A PAILA update is waiting. PAILA keeps running as before.',
    needsApp: '⏸️ A PAILA update is waiting: the PAILA app must be updated first.',
    rolledBack: '🔄 A PAILA update did not work and was undone. PAILA keeps running as before.',
    applyFailed: '⚠️ A PAILA update could not be installed. PAILA keeps running as before.',
    rollbackFailed: '🚨 A PAILA update failed and could not be undone. Please have PAILA looked at.',
    device: '⚠️ PAILA security check:',
    changes: 'New',
    reason: 'Reason',
    check: 'Security check',
    checkOk: 'OK',
    updateOk: 'the update is OK',
    butDevice: ', but on the device:',
    noResult: 'the check before installing gave no result. PAILA will try again later.',
    partial: ' (very large update, only partly reviewed)',
  },
  de: {
    installed: '✅ PAILA wurde aktualisiert.',
    testsFailed: '⚠️ Ein PAILA-Update wurde nicht installiert, weil seine Tests fehlgeschlagen sind. PAILA läuft unverändert weiter.',
    security: '🛑 Die Sicherheitsprüfung hat ein PAILA-Update gestoppt. PAILA läuft unverändert weiter.',
    reject: '🛑 Ein PAILA-Update wurde nicht installiert. PAILA läuft unverändert weiter.',
    defer: '⏸️ Ein PAILA-Update wartet noch. PAILA läuft unverändert weiter.',
    needsApp: '⏸️ Ein PAILA-Update wartet: Zuerst muss die PAILA-App aktualisiert werden.',
    rolledBack: '🔄 Ein PAILA-Update hat nicht funktioniert und wurde rückgängig gemacht. PAILA läuft unverändert weiter.',
    applyFailed: '⚠️ Ein PAILA-Update konnte nicht installiert werden. PAILA läuft unverändert weiter.',
    rollbackFailed: '🚨 Ein PAILA-Update ist fehlgeschlagen und liess sich nicht rückgängig machen. Bitte PAILA prüfen lassen.',
    device: '⚠️ PAILA-Sicherheitsprüfung:',
    changes: 'Neu',
    reason: 'Grund',
    check: 'Sicherheitsprüfung',
    checkOk: 'in Ordnung',
    updateOk: 'Das Update ist in Ordnung',
    butDevice: ', aber auf dem Gerät:',
    noResult: 'Die Prüfung vor der Installation ergab kein Resultat. PAILA versucht es später wieder.',
    partial: ' (sehr grosses Update, nur teilweise geprüft)',
  },
};

const textsFor = (language) => TEXTS[language] || TEXTS.en;
const issueLines = (issues, language) => issues.map((i) => `• ${describeSecurityIssue(i, language)}`);

/**
 * @param {object} o
 * @param {keyof typeof TEXTS.en} o.kind outcome of the update
 * @param {boolean} [o.noResult] the review failed, so `reason` is an internal text
 * @param {string} [o.technical] appended only when the owner opted in to details
 */
export function formatUpgradeMessage({
  kind, language = 'en', summary = '', reason = '', partial = false, noResult = false, deviceSecurity = null, technical = '',
}) {
  const t = textsFor(language);
  const lines = [t[kind]];
  if (kind === 'installed') {
    if (summary) lines.push(`${t.changes}: ${summary}`);
    const issues = deviceSecurity?.issues || [];
    lines.push(`${t.check}: ${issues.length ? t.updateOk : t.checkOk}${partial ? t.partial : ''}${issues.length ? t.butDevice : ''}`);
    lines.push(...issueLines(issues, language));
  } else if (noResult || reason) {
    lines.push(`${t.reason}: ${noResult ? t.noResult : reason}`);
  }
  if (technical) lines.push('', technical);
  return lines.join('\n');
}

export function formatDeviceSecurityMessage(issues, language = 'en') {
  return [textsFor(language).device, ...issueLines(issues, language)].join('\n');
}
