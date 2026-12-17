import { act, cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import Footer from './Footer';
import { Provider } from './ui/provider';

const statusPageUrl = 'https://velocorner.statuspage.io';

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it.each([
  ['none', 'All Systems Operational'],
  ['maintenance', 'Under Maintenance'],
  ['critical', 'Major System Outage'],
])('links to Statuspage with its description for %s', async (indicator, description) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ status: { indicator, description } })));
  render(<Provider><Footer /></Provider>);

  const link = await screen.findByRole('link', { name: description });
  expect(link.getAttribute('href')).toBe(statusPageUrl);
  expect(link.querySelector('[aria-hidden="true"]')).toBeTruthy();
});

it('keeps a plain status link when the request fails', async () => {
  const fetchStatus = vi.fn().mockRejectedValue(new Error('Network unavailable'));
  vi.stubGlobal('fetch', fetchStatus);

  await act(async () => {
    render(<Provider><Footer /></Provider>);
  });

  expect(fetchStatus).toHaveBeenCalledWith(`${statusPageUrl}/api/v2/status.json`, expect.anything());
  const link = screen.getByRole('link', { name: 'System status' });
  expect(link.getAttribute('href')).toBe(statusPageUrl);
  expect(link.querySelector('[aria-hidden="true"]')).toBeNull();
});
