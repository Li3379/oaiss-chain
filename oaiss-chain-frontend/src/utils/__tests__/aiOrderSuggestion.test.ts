import { describe, expect, it } from 'vitest'
import {
  ORDER_PRICE_MAX,
  ORDER_PRICE_MIN,
  deriveOrderSuggestion,
} from '../aiOrderSuggestion'
import type { MarketForecastResponse } from '../../types/ai'

function forecast(overrides: Partial<MarketForecastResponse> = {}): MarketForecastResponse {
  return {
    forecastDates: ['2026-05-22', '2026-05-23'],
    forecastPrices: [88.5, 89.1],
    lowerBound: [80.2, 81.0],
    upperBound: [96.8, 97.4],
    trend: 'up',
    modelVersion: '1.0.0',
    ...overrides,
  }
}

describe('deriveOrderSuggestion', () => {
  it('returns null when the forecast arrays are empty', () => {
    expect(deriveOrderSuggestion(forecast({ forecastDates: [], forecastPrices: [] }))).toBeNull()
  })

  it('returns null for insufficient-data responses', () => {
    expect(deriveOrderSuggestion(forecast({ trend: 'insufficient-data' }))).toBeNull()
  })

  it.each(['fallback', 'N/A', 'unknown', '', '  FALLBACK  '])(
    'returns null for degraded modelVersion %j',
    (modelVersion) => {
      expect(deriveOrderSuggestion(forecast({ modelVersion }))).toBeNull()
    },
  )

  it('takes low/mid/high from the three parallel series at index 0', () => {
    expect(deriveOrderSuggestion(forecast())).toEqual({
      low: 80.2,
      mid: 88.5,
      high: 96.8,
      clamped: false,
      source: 'model',
    })
  })

  it('respects an explicit index', () => {
    expect(deriveOrderSuggestion(forecast(), 1)).toEqual({
      low: 81,
      mid: 89.1,
      high: 97.4,
      clamped: false,
      source: 'model',
    })
  })

  it('clamps low below the absolute floor and high above the absolute ceiling', () => {
    const result = deriveOrderSuggestion(
      forecast({
        forecastPrices: [900],
        lowerBound: [0.4],
        upperBound: [1200],
      }),
    )
    expect(result).toEqual({
      low: ORDER_PRICE_MIN,
      mid: ORDER_PRICE_MAX,
      high: ORDER_PRICE_MAX,
      clamped: true,
      source: 'model',
    })
  })

  it('returns null when a series is shorter than the requested index', () => {
    const result = deriveOrderSuggestion(
      forecast({ forecastDates: ['2026-05-22'], lowerBound: [], upperBound: [] }),
    )
    expect(result).toBeNull()
  })

  it('returns null for a zero or negative mid price', () => {
    expect(deriveOrderSuggestion(forecast({ forecastPrices: [0] }))).toBeNull()
    expect(deriveOrderSuggestion(forecast({ forecastPrices: [-5] }))).toBeNull()
  })

  it('returns null for inverted bands (upper below mid or low above mid)', () => {
    expect(deriveOrderSuggestion(forecast({ upperBound: [70] }))).toBeNull()
    expect(deriveOrderSuggestion(forecast({ lowerBound: [95] }))).toBeNull()
    expect(deriveOrderSuggestion(forecast({ lowerBound: [99], upperBound: [90] }))).toBeNull()
  })

  it('returns null when a series is missing entirely', () => {
    expect(
      deriveOrderSuggestion({ ...forecast(), lowerBound: undefined } as never),
    ).toBeNull()
  })
})
