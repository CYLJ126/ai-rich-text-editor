import {i18nText} from '@/utils/i18n';
import React, {useRef, useState} from "react";
import {Form, Input, message, Modal} from "antd";
import {clearAccountSession} from '@/features/ai/storage';
import {history} from "@@/core/history";
import {useModel} from "@@/exports";
import {GMCrypto} from "@/utils/crypto/gmCrypto";
import {changeAccountPassword} from './changePasswordService';

/** 修改密码弹窗 */
const ChangePasswordModal: React.FC<{
  open: boolean;
  onCancel: () => void;
}> = ({open, onCancel}) => {
  const [form] = Form.useForm();
  const [loading, setLoading] = useState(false);
  const submitting = useRef(false);
  const [resultUnknown, setResultUnknown] = useState(false);
  const {initialState, setInitialState} = useModel('@@initialState');
  const {currentUser} = initialState ?? {};

  const handleOk = async () => {
    if (submitting.current || resultUnknown) return;
    submitting.current = true;
    try {
      const values = await form.validateFields();
      setLoading(true);

      const pubKey = localStorage.getItem('platform-public-key');
      if (!pubKey) {
        message.error(i18nText("app.account.components.changepasswordmodal.192f052e")).then();
        return;
      }
      if (!currentUser || !('userName' in currentUser) || typeof currentUser.userName !== 'string' || !currentUser.userName) {
        message.error(i18nText("app.account.components.changepasswordmodal.6daa422a")).then();
        return;
      }

      const sessionToken = localStorage.getItem('user_token');
      const result = await changeAccountPassword({
        userName: currentUser.userName,
        oldPassword: GMCrypto.sm2Encrypt(values.oldPassword, pubKey),
        newPassword: GMCrypto.sm2Encrypt(values.newPassword, pubKey),
      }, sessionToken);

      if (result === 'committed' || result === 'expired') {
        const sameSession = localStorage.getItem('user_token') === sessionToken;
        if (sameSession) {
          localStorage.removeItem('user_token');
          const accountId = currentUser.id ?? currentUser.userid;
          if (accountId != null) clearAccountSession(String(accountId));
          setInitialState((state) => localStorage.getItem('user_token') === null
            ? {...state, currentUser: undefined}
            : state);
        }
        handleCancel();
        if (result === 'committed') {
          message.success(i18nText('app.account.components.changepasswordmodal.07487ab2'));
        } else if (sameSession) {
          message.warning(i18nText('app.account.passwordChange.expired'));
        }
        if (sameSession) history.replace('/user/login');
      } else {
        if (result === 'unknown') {
          form.resetFields();
          setResultUnknown(true);
        }
        message.error(i18nText(`app.account.passwordChange.${result}`));
      }
    } catch (error) {
      // 表单校验失败或接口异常，不处理弹窗关闭
      if (typeof error === 'object' && error !== null && 'errorFields' in error) {
        // 表单校验错误，antd 自动展示，无需额外处理
        return;
      }
      message.error(i18nText("app.account.components.changepasswordmodal.d005f2ab"));
    } finally {
      submitting.current = false;
      setLoading(false);
    }
  };

  const handleCancel = () => {
    form.resetFields();
    setResultUnknown(false);
    onCancel();
  };

  return (
    <Modal
      title={i18nText("app.account.components.changepasswordmodal.4b44b122")}
      open={open}
      onOk={handleOk}
      onCancel={handleCancel}
      okText={i18nText("app.account.components.changepasswordmodal.01a20a77")}
      cancelText={i18nText("app.account.components.changepasswordmodal.df6b77ee")}
      confirmLoading={loading}
      okButtonProps={{disabled: resultUnknown}}
      destroyOnHidden={true}
    >
      <Form
        form={form}
        layout="vertical"
        autoComplete="off"
        style={{marginTop: 16}}
      >
        <Form.Item
          label={i18nText("app.account.components.changepasswordmodal.aec1363e")}
          name="oldPassword"
          rules={[
            {required: true, message: i18nText("app.account.components.changepasswordmodal.de68d7c6")},
            {min: 6, message: i18nText("app.account.components.changepasswordmodal.3400d748")},
          ]}
        >
          <Input.Password placeholder={i18nText("app.account.components.changepasswordmodal.de68d7c6")}/>
        </Form.Item>

        <Form.Item
          label={i18nText("app.account.components.changepasswordmodal.61595278")}
          name="newPassword"
          rules={[
            {required: true, message: i18nText("app.account.components.changepasswordmodal.4494a4a9")},
            {min: 6, message: i18nText("app.account.components.changepasswordmodal.3400d748")},
            ({getFieldValue}) => ({
              validator(_, value) {
                if (!value || getFieldValue('oldPassword') !== value) {
                  return Promise.resolve();
                }
                return Promise.reject(new Error(i18nText("app.account.components.changepasswordmodal.43a36df3")));
              },
            }),
          ]}
        >
          <Input.Password placeholder={i18nText("app.account.components.changepasswordmodal.4494a4a9")}/>
        </Form.Item>

        <Form.Item
          label={i18nText("app.account.components.changepasswordmodal.fcf61618")}
          name="confirmPassword"
          dependencies={['newPassword']}
          rules={[
            {required: true, message: i18nText("app.account.components.changepasswordmodal.cc2213b2")},
            ({getFieldValue}) => ({
              validator(_, value) {
                if (!value || getFieldValue('newPassword') === value) {
                  return Promise.resolve();
                }
                return Promise.reject(new Error(i18nText("app.account.components.changepasswordmodal.4adb4fff")));
              },
            }),
          ]}
        >
          <Input.Password placeholder={i18nText("app.account.components.changepasswordmodal.cc2213b2")}/>
        </Form.Item>
      </Form>
    </Modal>
  );
};
export default ChangePasswordModal;
