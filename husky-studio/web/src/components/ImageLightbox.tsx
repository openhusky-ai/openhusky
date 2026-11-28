import React, { useEffect } from 'react';
import { createPortal } from 'react-dom';
import { X } from 'lucide-react';
import type { TranslateFn } from '../lib/i18n';

interface ImageLightboxProps {
  src: string;
  alt?: string;
  onClose: () => void;
  t: TranslateFn;
}

export const ImageLightbox: React.FC<ImageLightboxProps> = ({ src, alt, onClose, t }) => {
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        onClose();
      }
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, [onClose]);

  const caption = alt || t('image.preview');

  return createPortal(
    <div
      role="dialog"
      aria-modal="true"
      aria-label={caption}
      onClick={onClose}
      className="fixed inset-0 z-[60] flex flex-col items-center justify-center p-4 sm:p-8 bg-black/82 backdrop-blur-sm"
    >
      <div className="fixed top-4 right-4 z-10 flex items-center gap-2">
        <button
          type="button"
          onClick={(e) => {
            e.stopPropagation();
            onClose();
          }}
          aria-label={t('common.close')}
          title={t('common.close')}
          className="w-9 h-9 rounded-full inline-flex items-center justify-center bg-white/12 hover:bg-white/22 text-white transition-colors cursor-pointer"
        >
          <X className="w-5 h-5" />
        </button>
      </div>

      <img
        src={src}
        alt={caption}
        onClick={(e) => e.stopPropagation()}
        className="max-w-[92vw] max-h-[84dvh] object-contain rounded-xl shadow-2xl select-none"
      />

      {alt && (
        <div
          onClick={(e) => e.stopPropagation()}
          className="mt-3 px-3 py-1 rounded-full bg-white/10 text-white/90 text-xs max-w-[85vw] truncate"
        >
          {alt}
        </div>
      )}
    </div>,
    document.body,
  );
};
