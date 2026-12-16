import {Spin} from 'antd';
import {i18nText} from '@/utils/i18n';

export default function ArticleLoading() {
  return <div className="flex h-full items-center justify-center" role="status"
              aria-label={i18nText('app.article.article.richtexteditor.9f483e3b')}>
    <Spin size="large" aria-hidden="true"/>
  </div>;
}
