import {App} from 'antd';
import {useState} from 'react';
import {i18nText} from '@/utils/i18n';

async function readImageBlob(src: string) {
  const response = await fetch(src);
  if (!response.ok) throw new Error('Could not load image');
  return response.blob();
}

async function getClipboardPng(src: string | Blob): Promise<Blob> {
  const source = typeof src === 'string' ? await readImageBlob(src) : src;
  if (source.type === 'image/png') return source;

  const url = URL.createObjectURL(source);
  const image = new Image();
  const canvas = document.createElement('canvas');
  try {
    image.src = url;
    await image.decode();
    canvas.width = image.naturalWidth;
    canvas.height = image.naturalHeight;
    const context = canvas.getContext('2d');
    if (!context) throw new Error('Could not open canvas');
    context.drawImage(image, 0, 0);
  } finally {
    URL.revokeObjectURL(url);
  }

  return new Promise((resolve, reject) => {
    canvas.toBlob((blob) => {
      if (blob) resolve(blob);
      else reject(new Error(i18nText('app.article.image.imagepreview.e068a8ee')));
    }, 'image/png');
  });
}

export function useImageClipboard() {
  const {message} = App.useApp();
  const [copying, setCopying] = useState(false);

  const copyImage = async (src: string | Blob) => {
    setCopying(true);
    try {
      const blob = await getClipboardPng(src);
      await navigator.clipboard.write([new ClipboardItem({'image/png': blob})]);
      message.success(i18nText('app.article.image.imagepreview.56c04ac0'));
    } catch {
      message.error(i18nText('app.article.image.imagepreview.3b348d0f'));
    } finally {
      setCopying(false);
    }
  };

  return {copying, copyImage};
}
