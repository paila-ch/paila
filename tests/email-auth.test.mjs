import test from 'node:test';
import assert from 'node:assert/strict';
import {
  extractAddress,
  domainOf,
  selectTrustedAuthResults,
  parseAuthResults,
  isSenderDomainAuthenticated,
} from '../brain/src/email-auth.mjs';

const GENUINE_DMARC =
  'mx.google.com; dkim=pass header.i=@x.ch header.s=s1 header.b=abc; ' +
  'spf=pass smtp.mailfrom=owner@x.ch; ' +
  'dmarc=pass (p=REJECT sp=REJECT dis=NONE) header.from=x.ch';

const ALIGNED_DKIM_HEADER_D =
  'mx.google.com; dkim=pass header.d=x.ch header.s=s1; ' +
  'spf=neutral smtp.mailfrom=owner@x.ch; dmarc=none header.from=x.ch';

const ALIGNED_DKIM_HEADER_I =
  'mx.google.com; dkim=pass header.i=@x.ch header.s=s1; spf=none';

const UNALIGNED_DKIM =
  'mx.google.com; dkim=pass header.i=@evil.example header.d=evil.example header.s=s1; ' +
  'spf=pass smtp.mailfrom=bounce@evil.example';

test('DMARC pass, aligned DKIM pass, and DKIM pass for another domain', () => {
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', GENUINE_DMARC), true);
  assert.equal(isSenderDomainAuthenticated('Owner <owner@x.ch>', ALIGNED_DKIM_HEADER_D), true);
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', ALIGNED_DKIM_HEADER_I), true);
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', UNALIGNED_DKIM), false);
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', 'mx.google.com; dkim=pass; spf=pass'), false);
});

test('SPF pass only, dmarc=fail with aligned dkim=pass, and missing header', () => {
  const spfOnly = 'mx.google.com; spf=pass smtp.mailfrom=owner@x.ch';
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', spfOnly), false);

  const dmarcFailWithAlignedDkim =
    'mx.google.com; dkim=pass header.d=x.ch header.i=@x.ch; ' +
    'spf=pass smtp.mailfrom=owner@x.ch; dmarc=fail header.from=x.ch';
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', dmarcFailWithAlignedDkim), false);

  const dmarcPermerrorWithAlignedDkim =
    'mx.google.com; dkim=pass header.d=x.ch; dmarc=permerror header.from=x.ch';
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', dmarcPermerrorWithAlignedDkim), false);

  const dmarcTemperrorWithAlignedDkim =
    'mx.google.com; dkim=pass header.d=x.ch; dmarc=temperror header.from=x.ch';
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', dmarcTemperrorWithAlignedDkim), false);

  assert.equal(isSenderDomainAuthenticated('owner@x.ch', ''), false);
  assert.equal(selectTrustedAuthResults([]), '');
});

test('selectTrustedAuthResults ignores forged second header and foreign authserv-id', () => {
  const spoofedTop = 'mx.google.com; spf=pass smtp.mailfrom=b@evil.com; dmarc=fail header.from=x.ch';
  const forgedSecondHeader = [
    { name: 'Delivered-To', value: 'paila@gmail.com' },
    { name: 'Authentication-Results', value: spoofedTop },
    { name: 'authentication-results', value: 'mx.google.com; dmarc=pass header.from=x.ch' },
  ];
  const selected = selectTrustedAuthResults(forgedSecondHeader);
  assert.equal(selected, spoofedTop);
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', selected), false);

  const foreignTop = [
    { name: 'Authentication-Results', value: 'mx.google.com.evil; dmarc=pass header.from=x.ch' },
    { name: 'Authentication-Results', value: GENUINE_DMARC },
  ];
  assert.equal(selectTrustedAuthResults(foreignTop), '');

  const otherServer = [
    { name: 'Authentication-Results', value: 'mail.other.net; dmarc=pass header.from=x.ch' },
  ];
  assert.equal(selectTrustedAuthResults(otherServer), '');
  assert.equal(selectTrustedAuthResults(otherServer, 'mail.other.net'), 'mail.other.net; dmarc=pass header.from=x.ch');
});

test('rejects dmarc=pass and aligned props hidden in comments or quoted strings', () => {
  const inComment =
    'mx.google.com; spf=pass (dmarc=pass header.from=x.ch) smtp.mailfrom=evil@y.com';
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', inComment), false);

  const inCommentClause =
    'mx.google.com; (dmarc=pass header.from=x.ch) spf=pass smtp.mailfrom=evil@y.com';
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', inCommentClause), false);

  const inQuotedClause =
    'mx.google.com; spf=pass smtp.mailfrom="a; dmarc=pass header.from=x.ch"';
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', inQuotedClause), false);

  const inQuotedProp =
    'mx.google.com; dkim=pass header.b="sig header.d=x.ch header.i=@x.ch" header.d=evil.com';
  assert.equal(isSenderDomainAuthenticated('owner@x.ch', inQuotedProp), false);

  const parsed = parseAuthResults(inQuotedProp);
  assert.equal(parsed.length, 1);
  assert.equal(parsed[0].props['header.d'], 'evil.com');
  assert.equal(parsed[0].props['header.i'], undefined);
});

test('strict From extraction and exact domain matching (quoted display name, two mailboxes, subdomain vs parent)', () => {
  assert.equal(extractAddress('"owner@x.ch" <evil@y.com>'), 'evil@y.com');
  assert.equal(extractAddress('"<owner@x.ch>" <evil@y.com>'), 'evil@y.com');
  assert.equal(extractAddress('Name (<owner@x.ch>) <evil@y.com>'), 'evil@y.com');
  assert.equal(domainOf('"owner@x.ch" <evil@y.com>'), 'y.com');

  assert.equal(extractAddress('owner@x.ch, evil@y.com'), '');
  assert.equal(extractAddress('<owner@x.ch> <evil@y.com>'), '');
  assert.equal(extractAddress('owner@x.ch <evil@y.com>'), '');
  assert.equal(extractAddress('Admins: owner@x.ch;'), '');
  assert.equal(extractAddress('Name <owner@x.ch>trailing'), '');
  assert.equal(extractAddress('owner@x.ch\r\nBcc: evil@y.com'), '');

  // Subdomain vs parent domain: must match exactly
  const parentDkim = 'mx.google.com; dkim=pass header.d=x.ch header.i=@x.ch';
  assert.equal(isSenderDomainAuthenticated('user@sub.x.ch', parentDkim), false);

  const subDkim = 'mx.google.com; dkim=pass header.d=sub.x.ch header.i=@sub.x.ch';
  assert.equal(isSenderDomainAuthenticated('user@x.ch', subDkim), false);
  assert.equal(isSenderDomainAuthenticated('user@sub.x.ch', subDkim), true);

  const parentDmarc = 'mx.google.com; dmarc=pass header.from=x.ch';
  assert.equal(isSenderDomainAuthenticated('user@sub.x.ch', parentDmarc), false);
});
