import {Navigate, useLocation} from '@umijs/max';

export default function LegacyArticleRedirect() {
  const {search, hash} = useLocation();
  return <Navigate to={{pathname: '/Article', search, hash}} replace/>;
}
