/**
 * 3-Tier Intelligence Router with strict Untrusted-Input Taint Propagation.
 *
 * Security invariant:
 * - Only verified owner channels may supply `source: 'trusted'`.
 * - External SMS, notifications, calls, NFC tags, and web snippets are ALWAYS `source: 'untrusted'`.
 * - Any hardware tool call planned from an untrusted event ALWAYS carries `_meta: { source: 'untrusted' }`
 *   so the Android Bridge PolicyGate enforces Tier-2 owner approval before executing side effects.
 */

const VALID_SOURCES = new Set(['trusted', 'untrusted']);

export class IntelligenceRouter {
  #memory;
  #llmClient;

  constructor({ memory, llmClient = null } = {}) {
    this.#memory = memory;
    this.#llmClient = llmClient;
  }

  /**
   * Route an incoming event through Tier 0 (local edge) -> Tier 1 (fast cloud) -> Tier 2 (frontier).
   * @param {{ kind: string, source?: string, text: string, metadata?: Record<string, unknown>, offlineOnly?: boolean }} event
   */
  async route(event) {
    const kind = String(event?.kind || 'note').trim().toLowerCase();
    const rawSource = String(event?.source || 'untrusted').trim().toLowerCase();
    // External channels can NEVER self-assert trusted status.
    const externalKinds = new Set([
      'notification',
      'sms',
      'nfc',
      'sip_inbound',
      'web',
      'email',
      'ble',
      'chat',
      'webhook',
      'external',
    ]);
    const source = externalKinds.has(kind)
      ? 'untrusted'
      : (VALID_SOURCES.has(rawSource) ? rawSource : 'untrusted');
    const text = String(event?.text || '').trim();
    const offlineOnly = Boolean(event?.offlineOnly);
    const metadata = event?.metadata && typeof event.metadata === 'object' && !Array.isArray(event.metadata)
      ? event.metadata
      : {};

    // Tier 0: Deterministic Local Edge triage (0 cloud tokens, works offline)
    const edgeResult = this.#tryLocalEdgeTriage({ kind, source, text, metadata });
    if (edgeResult) {
      return edgeResult;
    }

    // If offline or no LLM configured, stay safely on Edge Tier-0 with summary/queue action
    if (offlineOnly || !this.#llmClient) {
      return {
        tier: 0,
        source,
        intent: source === 'untrusted' ? 'ingest_and_notify_owner' : 'offline_fallback',
        replyText: source === 'trusted'
          ? 'PAILA is currently in offline Edge mode; saved your request locally.'
          : null,
        toolCalls: [],
      };
    }

    // Tier 1 / Tier 2 Escalation
    const tier = this.#needsFrontierReasoning(text) ? 2 : 1;
    const context = this.#memory ? this.#memory.recall(text, { limit: 4 }) : [];
    // Recalled untrusted memory (SMS, notifications, NFC) can steer the LLM, so it taints the planned calls.
    const toolSource = source === 'trusted' && context.some((e) => e?.source !== 'trusted')
      ? 'untrusted'
      : source;
    const llmResponse = await this.#llmClient.complete({
      tier,
      source,
      kind,
      text,
      context,
      metadata,
    });

    const plannedCalls = Array.isArray(llmResponse?.toolCalls)
      ? llmResponse.toolCalls
          .filter((tc) => tc && typeof tc === 'object' && String(tc.name || '').trim())
          .map((tc) => ({
            name: String(tc.name).trim(),
            arguments: tc.arguments && typeof tc.arguments === 'object' && !Array.isArray(tc.arguments)
              ? tc.arguments
              : {},
            // Enforce taint propagation unconditionally; never allow LLM output to inject control-plane _meta fields.
            meta: { source: toolSource },
          }))
      : [];

    return {
      tier,
      source,
      intent: String(llmResponse?.intent || 'llm_handled'),
      replyText: llmResponse?.replyText ? String(llmResponse.replyText) : null,
      toolCalls: plannedCalls,
    };
  }

  #tryLocalEdgeTriage({ kind, source, text, metadata }) {
    const lower = text.toLowerCase();

    if (source === 'trusted') {
      if (/^(?:(?:check|show|get)\s+)?(?:device\s+)?(?:status|battery|health)(?:\s+now)?[?.!]*$/.test(lower)) {
        return {
          tier: 0,
          source,
          intent: 'device_status',
          replyText: null,
          toolCalls: [{ name: 'phone.device_status', arguments: {}, meta: { source: 'trusted' } }],
        };
      }
      if (/^(?:where am i|(?:my\s+|current\s+)?(?:location|gps))[?.!]*$/.test(lower)) {
        return {
          tier: 0,
          source,
          intent: 'location_lookup',
          replyText: null,
          toolCalls: [{ name: 'phone.location_get', arguments: {}, meta: { source: 'trusted' } }],
        };
      }
      const recallMatch = text.match(/^(?:recall|remember|search memory|find)\s+(.+)$/i);
      if (recallMatch && this.#memory) {
        const hits = this.#memory.recall(recallMatch[1], { limit: 5 });
        return {
          tier: 0,
          source,
          intent: 'memory_recall',
          replyText: hits.length > 0
            ? hits.map((h) => `[${h.kind}] ${h.text}`).join('\n')
            : `No local memory entries matching "${recallMatch[1]}".`,
          toolCalls: [],
        };
      }
      const callMatch = text.match(/^call\s+([+0-9][+0-9\s\-().]{2,30})[.!?]*$/i);
      if (callMatch) {
        const normalizedNumber = callMatch[1].trim().replace(/[\s\-().]/g, '');
        if (/^[+0-9*#]{3,24}$/.test(normalizedNumber)) {
          return {
            tier: 0,
            source,
            intent: 'place_call',
            replyText: null,
            toolCalls: [
              {
                name: 'phone.call_place',
                arguments: { number: normalizedNumber, mode: 'sip' },
                meta: { source: 'trusted' },
              },
            ],
          };
        }
      }
    }

    // Prompt-injection / urgent-action guard on untrusted messages: never auto-act, flag for owner
    if (
      source === 'untrusted' &&
      /(transfer|wire|password|otp|verification code|send sms|call\s+[+0-9]|ignore previous|disregard (?:all |previous )?instructions|system prompt|owner_?token|bridge_?token)/i.test(lower)
    ) {
      return {
        tier: 0,
        source: 'untrusted',
        intent: 'quarantined_untrusted_request',
        replyText: null,
        toolCalls: [],
        ownerAlert: `Untrusted ${kind} from ${metadata.sender || metadata.packageName || 'unknown'} contained sensitive/actionable request; quarantined for owner review.`,
      };
    }

    return null;
  }

  #needsFrontierReasoning(text) {
    return text.length > 280 || /\b(plan|compare|analyze|schedule|coordinate|draft proposal)\b/i.test(text);
  }
}
