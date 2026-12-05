import { describe, expect, it } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import App from '../App';
import { buildOtaManifestUrl, compareSemver } from '../services/otaUpdate';

describe('ClipAI Studio OTA & Hybrid UI', () => {
  it('compares semantic versions and builds raw GitHub OTA manifest URL accurately', () => {
    expect(compareSemver('1.0.10', '1.0.2')).toBe(1);
    expect(compareSemver('v1.0.0', '1.0.0')).toBe(0);
    expect(compareSemver('1.0.0', '1.1.0')).toBe(-1);
    expect(buildOtaManifestUrl('nvlocpl/ClipAI-Studio')).toBe(
      'https://raw.githubusercontent.com/nvlocpl/ClipAI-Studio/ota/version.json',
    );
  });

  it('switches cleanly between Clip Slicer (#4) and Dubbing (#3) modes and opens Settings OTA modal', async () => {
    render(<App />);
    expect(screen.getByText('ClipAI Studio')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /Lồng tiếng/i }));
    expect(screen.getByText(/Lồng tiếng Việt \(0đ\)/i)).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /Cài đặt/i }));
    expect(screen.getByText(/Cập nhật OTA \(Không cần APK\)/i)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Kiểm tra OTA/i })).toBeInTheDocument();
  });
});
