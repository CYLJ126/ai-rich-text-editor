import React from 'react';
import {IcpFiling} from '@/components/Footer';
import WebsiteInfos from './WebsiteInfos';
import KeepAlive from 'react-activation';

function HomePage() {
  return (
    <div className="flex min-h-dvh flex-col">
      <WebsiteInfos />
      <div className="mt-auto pb-2">
        <IcpFiling />
      </div>
    </div>
  );
}

export default () => {
  return (
    <KeepAlive name="/HomePage">
      <HomePage />
    </KeepAlive>
  );
};
