import katex, {type KatexOptions} from 'katex';
import {i18nText} from '@/utils/i18n';

export function renderMathFormula(latex: string, options: KatexOptions) {
  if (!latex.trim()) return {html: '', error: ''};
  try {
    return {html: katex.renderToString(latex, {...options, throwOnError: true}), error: ''};
  } catch (error) {
    return {
      html: '',
      error: error instanceof Error ? error.message : i18nText('app.article.mathformula.mathformulamodal.48c97624'),
    };
  }
}
