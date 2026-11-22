export const imageAlignments = ['left', 'center', 'right'] as const;

export type ImageAlignment = typeof imageAlignments[number];

export function isImageAlignment(value: unknown): value is ImageAlignment {
  return imageAlignments.some(alignment => alignment === value);
}

export function imageAlignmentMargins(alignment: ImageAlignment) {
  return {
    marginLeft: alignment === 'left' ? '0' : 'auto',
    marginRight: alignment === 'right' ? '0' : 'auto',
  };
}
