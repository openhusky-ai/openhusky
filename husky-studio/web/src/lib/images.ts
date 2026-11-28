export interface PendingImageAttachment {
  id: string;
  name: string;
  mimeType: string;
  base64Data: string;
  dataUrl: string;
  sizeBytes: number;
  width?: number;
  height?: number;
}

export type ImageValidationError =
  | { code: 'unsupported'; fileName: string }
  | { code: 'too_large'; fileName: string }
  | { code: 'limit_reached'; max: number }
  | { code: 'read_failed'; fileName: string };

export const ACCEPTED_IMAGE_TYPES = new Set([
  'image/png',
  'image/jpeg',
  'image/webp',
  'image/gif',
]);

export const MAX_IMAGE_ATTACHMENTS = 4;
export const MAX_IMAGE_RAW_BYTES = 10 * 1024 * 1024; // 10 MiB
const DOWNSCALE_MAX_EDGE = 2048;
const DOWNSCALE_BYTES_THRESHOLD = Math.round(1.5 * 1024 * 1024); // 1.5 MiB
const JPEG_QUALITY = 0.86;

let nextAttachmentSeq = 1;

function createAttachmentId(): string {
  return `img-${Date.now()}-${nextAttachmentSeq++}`;
}

export function formatImageBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B';
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

function estimateBase64Bytes(base64: string): number {
  const padding = base64.endsWith('==') ? 2 : base64.endsWith('=') ? 1 : 0;
  return Math.max(0, Math.floor((base64.length * 3) / 4) - padding);
}

function readFileAsDataUrl(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      if (typeof reader.result === 'string') {
        resolve(reader.result);
      } else {
        reject(new Error('Unexpected FileReader result'));
      }
    };
    reader.onerror = () => reject(reader.error ?? new Error('Failed to read image file'));
    reader.readAsDataURL(file);
  });
}

function loadImageElement(src: string): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const img = new Image();
    img.onload = () => resolve(img);
    img.onerror = () => reject(new Error('Failed to decode image'));
    img.src = src;
  });
}

function parseDataUrl(dataUrl: string, fallbackMime: string): { mimeType: string; base64Data: string } {
  const marker = ';base64,';
  const idx = dataUrl.indexOf(marker);
  if (!dataUrl.startsWith('data:') || idx < 0) {
    throw new Error('Invalid image data URL');
  }
  const mime = dataUrl.slice(5, idx).trim() || fallbackMime;
  const base64Data = dataUrl.slice(idx + marker.length);
  return { mimeType: mime, base64Data };
}

function normalizeMimeType(file: File): string {
  if (file.type) {
    const lower = file.type.toLowerCase();
    if (lower === 'image/jpg') return 'image/jpeg';
    return lower;
  }
  const lowerName = file.name.toLowerCase();
  if (lowerName.endsWith('.png')) return 'image/png';
  if (lowerName.endsWith('.jpg') || lowerName.endsWith('.jpeg')) return 'image/jpeg';
  if (lowerName.endsWith('.webp')) return 'image/webp';
  if (lowerName.endsWith('.gif')) return 'image/gif';
  return '';
}

async function prepareSingleImage(file: File, mimeType: string): Promise<PendingImageAttachment> {
  const rawDataUrl = await readFileAsDataUrl(file);

  // Preserve animated GIFs verbatim
  if (mimeType === 'image/gif') {
    const parsed = parseDataUrl(rawDataUrl, 'image/gif');
    let width: number | undefined;
    let height: number | undefined;
    try {
      const img = await loadImageElement(rawDataUrl);
      width = img.naturalWidth || undefined;
      height = img.naturalHeight || undefined;
    } catch {
      // ignore dimension probe errors
    }
    return {
      id: createAttachmentId(),
      name: file.name || 'image.gif',
      mimeType: parsed.mimeType,
      base64Data: parsed.base64Data,
      dataUrl: rawDataUrl,
      sizeBytes: file.size || estimateBase64Bytes(parsed.base64Data),
      width,
      height,
    };
  }

  let img: HTMLImageElement;
  try {
    img = await loadImageElement(rawDataUrl);
  } catch {
    const parsed = parseDataUrl(rawDataUrl, mimeType);
    return {
      id: createAttachmentId(),
      name: file.name || 'image',
      mimeType: parsed.mimeType,
      base64Data: parsed.base64Data,
      dataUrl: rawDataUrl,
      sizeBytes: file.size || estimateBase64Bytes(parsed.base64Data),
    };
  }

  const naturalWidth = img.naturalWidth;
  const naturalHeight = img.naturalHeight;
  const maxEdge = Math.max(naturalWidth, naturalHeight);
  const needsDownscale = maxEdge > DOWNSCALE_MAX_EDGE || file.size > DOWNSCALE_BYTES_THRESHOLD;

  if (!needsDownscale) {
    const parsed = parseDataUrl(rawDataUrl, mimeType);
    return {
      id: createAttachmentId(),
      name: file.name || 'image',
      mimeType: parsed.mimeType,
      base64Data: parsed.base64Data,
      dataUrl: rawDataUrl,
      sizeBytes: file.size || estimateBase64Bytes(parsed.base64Data),
      width: naturalWidth,
      height: naturalHeight,
    };
  }

  const scale = maxEdge > DOWNSCALE_MAX_EDGE ? DOWNSCALE_MAX_EDGE / maxEdge : 1;
  const targetWidth = Math.max(1, Math.round(naturalWidth * scale));
  const targetHeight = Math.max(1, Math.round(naturalHeight * scale));

  const canvas = document.createElement('canvas');
  canvas.width = targetWidth;
  canvas.height = targetHeight;
  const ctx = canvas.getContext('2d');
  if (!ctx) {
    const parsed = parseDataUrl(rawDataUrl, mimeType);
    return {
      id: createAttachmentId(),
      name: file.name || 'image',
      mimeType: parsed.mimeType,
      base64Data: parsed.base64Data,
      dataUrl: rawDataUrl,
      sizeBytes: file.size || estimateBase64Bytes(parsed.base64Data),
      width: naturalWidth,
      height: naturalHeight,
    };
  }

  ctx.imageSmoothingEnabled = true;
  ctx.imageSmoothingQuality = 'high';
  ctx.drawImage(img, 0, 0, targetWidth, targetHeight);

  // Keep PNG if original was PNG and the resized PNG fits comfortably under the threshold;
  // otherwise encode crisp JPEG (0.86) for fast tunnel upload.
  let outDataUrl: string;
  if (mimeType === 'image/png') {
    const pngCandidate = canvas.toDataURL('image/png');
    const pngBytes = estimateBase64Bytes(parseDataUrl(pngCandidate, 'image/png').base64Data);
    outDataUrl =
      pngBytes <= DOWNSCALE_BYTES_THRESHOLD
        ? pngCandidate
        : canvas.toDataURL('image/jpeg', JPEG_QUALITY);
  } else {
    outDataUrl = canvas.toDataURL('image/jpeg', JPEG_QUALITY);
  }

  const parsed = parseDataUrl(outDataUrl, 'image/jpeg');
  return {
    id: createAttachmentId(),
    name: file.name || 'image.jpg',
    mimeType: parsed.mimeType,
    base64Data: parsed.base64Data,
    dataUrl: outDataUrl,
    sizeBytes: estimateBase64Bytes(parsed.base64Data),
    width: targetWidth,
    height: targetHeight,
  };
}

export async function processImageFiles(
  files: File[],
  existingCount: number,
): Promise<{
  attachments: PendingImageAttachment[];
  errors: ImageValidationError[];
}> {
  const attachments: PendingImageAttachment[] = [];
  const errors: ImageValidationError[] = [];
  let remaining = Math.max(0, MAX_IMAGE_ATTACHMENTS - existingCount);
  let limitReported = false;

  for (const file of files) {
    const mimeType = normalizeMimeType(file);
    if (!ACCEPTED_IMAGE_TYPES.has(mimeType)) {
      errors.push({ code: 'unsupported', fileName: file.name || 'file' });
      continue;
    }
    if (remaining <= 0) {
      if (!limitReported) {
        errors.push({ code: 'limit_reached', max: MAX_IMAGE_ATTACHMENTS });
        limitReported = true;
      }
      continue;
    }
    if (file.size > MAX_IMAGE_RAW_BYTES) {
      errors.push({ code: 'too_large', fileName: file.name || 'image' });
      continue;
    }
    try {
      const prepared = await prepareSingleImage(file, mimeType);
      attachments.push(prepared);
      remaining -= 1;
    } catch {
      errors.push({ code: 'read_failed', fileName: file.name || 'image' });
    }
  }

  return { attachments, errors };
}
