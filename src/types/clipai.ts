export type AppTab = 'SLICER' | 'DUBBING';

export type ReframeMode = 'AUTO_FACE_TRACK' | 'SPLIT_TWO_SPEAKERS' | 'AMBIENT_BLUR';

export type DubVoice = 'NAM_MINH' | 'HOAI_MY';

export type SubtitleStyle = 'CAPCUT_YELLOW' | 'PILL_DARK' | 'CLEAN_WHITE';

export type ExportTarget = 'YOUTUBE_SHORTS' | 'TIKTOK' | 'SYSTEM_SHARE';

export interface HeatmapMarker {
  startMs: number;
  durationMs: number;
  intensity: number;
}

export interface CaptionSegment {
  id: string;
  startMs: number;
  endMs: number;
  originalText: string;
  translatedText: string;
}

export interface ClipSuggestion {
  id: string;
  titleHook: string;
  startMs: number;
  endMs: number;
  score: number;
  reason: string;
  suggestedReframe: ReframeMode;
  captions: CaptionSegment[];
}

export interface StudioSettings {
  defaultVoice: DubVoice;
  voiceSpeed: number;
  bgmDuckPercent: number;
  subtitleStyle: SubtitleStyle;
  watermarkText: string;
  topHeadlineEnabled: boolean;
  preferCasSharpen: boolean;
  geminiFreeKey: string;
  groqFreeKey: string;
  otaRepoSlug: string;
}

export interface VideoAnalysisResult {
  sourceKind: 'youtube' | 'local';
  videoId?: string;
  localVideoPath?: string;
  streamUrl?: string;
  hdVideoUrl?: string;
  audioOnlyUrl?: string;
  streamUserAgent?: string;
  title: string;
  durationMs: number;
  width: number;
  height: number;
  bitrateBps: number;
  frameRate: number;
  heatmap: HeatmapMarker[];
  suggestions: ClipSuggestion[];
  captions: CaptionSegment[];
}

export interface RenderSummary {
  outputPath: string;
  shareUriString: string;
  previewVideoUrl?: string;
  titleCaption: string;
  width: number;
  height: number;
  fileSizeBytes: number;
  durationSec: number;
  savedToDevice: boolean;
}

export const DEFAULT_STUDIO_SETTINGS: StudioSettings = {
  defaultVoice: 'NAM_MINH',
  voiceSpeed: 1.15,
  bgmDuckPercent: 25,
  subtitleStyle: 'CAPCUT_YELLOW',
  watermarkText: '@LocShorts',
  topHeadlineEnabled: true,
  preferCasSharpen: true,
  geminiFreeKey: '',
  groqFreeKey: '',
  otaRepoSlug: 'nvlocpl/ClipAI-Studio',
};
