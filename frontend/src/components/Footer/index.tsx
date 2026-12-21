import { GithubOutlined } from '@ant-design/icons';
import { Divider } from 'antd';
import { createStyles } from 'antd-style';
import React from 'react';

const REPO_URL = "https://github.com/CYLJ126/ai-rich-text-editor";

const useStyles = createStyles(({ token, css }) => ({
  footer: css`
    flex: none;
    padding: 8px 12px max(12px, env(safe-area-inset-bottom));
    text-align: center;
    color: ${token.colorTextDescription};
    font-size: ${token.fontSizeSM}px;
    line-height: ${token.lineHeight};
    background: transparent;

    @media (max-height: 480px) {
      padding-block: 2px max(4px, env(safe-area-inset-bottom));
    }
  `,
  link: css`
    color: ${token.colorTextDescription};
    text-decoration: none;
    transition: color ${token.motionDurationMid};

    &:hover, &:focus-visible {
      color: ${token.colorText};
      text-decoration: underline;
    }
  `,
  meta: css`
    display: flex;
    align-items: center;
    justify-content: center;
    flex-wrap: wrap;
    gap: 0 4px;
  `,
  filing: css`
    display: block;
    width: fit-content;
    margin-inline: auto;
    font-size: ${token.fontSizeSM}px;
    line-height: 24px;
    color: ${token.colorTextSecondary};
    white-space: nowrap;
  `,
}));

export function IcpFiling() {
  const { styles, cx } = useStyles();
  const config = window.__ARTE_ICP__;
  const number = config?.number?.trim();
  const hostname = window.location.hostname.toLowerCase();
  if (!number || !hostname || !config?.domains?.split(',').some(domain => domain.trim().toLowerCase() === hostname)) {
    return null;
  }

  return (
    <a className={cx(styles.link, styles.filing)} href="https://beian.miit.gov.cn/"
       target="_blank" rel="noopener noreferrer">
      {number}
    </a>
  );
}

const Footer: React.FC = () => {
  const { styles } = useStyles();
  const year = new Date().getFullYear();

  return (
    <footer className={styles.footer}>
      <div className={styles.meta}>
        <span>AI Rich Text Editor &copy; {year}</span>
        <Divider orientation="vertical" />
        <a
          className={styles.link}
          href={REPO_URL}
          target="_blank"
          rel="noopener noreferrer"
        >
          <GithubOutlined style={{ marginRight: 4 }} />
          GitHub
        </a>
      </div>
      <IcpFiling />
    </footer>
  );
};

export default Footer;
