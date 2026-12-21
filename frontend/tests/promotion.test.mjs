import { test } from 'node:test'
import assert from 'node:assert/strict'
import { homePromotion, eligibleOffer, limitPromotion, showUsage } from '../src/promotion.ts'

const info = (plan, extra = {}) => ({
  plan, billingEnabled: true, admin: false,
  maxMailboxes: plan === 'FREE' ? 1 : plan === 'PRO' ? 5 : 15,
  offers: [{ plan: 'PRO' }, { plan: 'BUSINESS' }], ...extra,
});

test('no home offer until mailbox is connected, or for admin / disabled billing / Business', () => {
  assert.equal(homePromotion(info('FREE'), 0), null);
  assert.equal(homePromotion(info('FREE', { admin: true }), 1), null);
  assert.equal(homePromotion(info('FREE', { billingEnabled: false }), 1), null);
  assert.equal(homePromotion(info('BUSINESS'), 2), null);
  assert.equal(homePromotion(null, 1), null);
});
test('available trial, Free and Pro have appropriate offers', () => {
  assert.equal(homePromotion(info('FREE', { trialAvailable: true, trialDays: 7 }), 1), 'home_trial');
  assert.equal(homePromotion(info('FREE'), 1), 'home_pro');
  assert.equal(homePromotion(info('PRO'), 1), 'home_business');
  assert.equal(homePromotion(info('FREE', { offers: [] }), 1), null);
  assert.equal(eligibleOffer(info('PRO'), 'PRO'), false);
});
test('limit and usage thresholds are respected', () => {
  assert.equal(limitPromotion(info('FREE'), 1), 'limit_pro');
  assert.equal(limitPromotion(info('PRO'), 4), null);
  assert.equal(limitPromotion(info('PRO'), 5), 'limit_business');
  assert.equal(limitPromotion(info('BUSINESS'), 15), null);
  assert.equal(showUsage(info('PRO'), 3), false);
  assert.equal(showUsage(info('PRO'), 4), true);
  assert.equal(showUsage(info('PRO', { admin: true }), 5), false);
});
