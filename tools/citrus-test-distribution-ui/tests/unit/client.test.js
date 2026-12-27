import { jest } from '@jest/globals';
import { SessionClient } from '../../src/main/resources/META-INF/resources/dist-ui/auth/client.js';

test('only deliberate activity extends idle time and a forbidden response preserves identity', async () => {
  const send = jest.fn().mockImplementation(async () => ({ok:true,status:204,text:async()=>''}));
  const client = new SessionClient(send);
  client.account = {csrfToken:'bound'};
  await client.request('/api/v1/sessions');
  expect(send).toHaveBeenCalledTimes(1);
  await client.activity(); await client.activity();
  expect(send).toHaveBeenCalledTimes(2);
  expect(send.mock.calls[1][1].headers['X-CSRF-Token']).toBe('bound');
  await client.request('/api/v1/sessions/one/abort','POST',{});
  expect(send.mock.calls[2][1].headers['X-CSRF-Token']).toBe('bound');
  send.mockResolvedValueOnce({ok:false,status:403,text:async()=>'{}'});
  await expect(client.request('/api/users')).rejects.toMatchObject({status:403});
  expect(client.account.csrfToken).toBe('bound');
});

test('a forbidden dashboard action refreshes permissions without repeating the write',async () => {
  const account={id:'1',authorities:['ROLE_MEMBER'],csrfToken:'bound'};
  const send=jest.fn()
    .mockResolvedValueOnce({ok:false,status:403,text:async()=>'{}'})
    .mockResolvedValueOnce({ok:true,status:200,text:async()=>JSON.stringify(account)});
  const client=new SessionClient(send);
  client.account={...account,authorities:['ROLE_ADMIN']};
  await expect(client.request('/api/v1/workers/w/drain','POST')).rejects.toMatchObject({status:403});
  expect(client.account.authorities).toEqual(['ROLE_MEMBER']);
  expect(send.mock.calls.map(([path])=>path)).toEqual(['/api/v1/workers/w/drain','/api/account']);
});

test('unchanged permissions after a denial leave the mounted screen in place', async () => {
  const account = { authorities: ['ROLE_MEMBER'], csrfToken: 'bound' };
  const send = jest.fn()
    .mockResolvedValueOnce({ok: false, status: 403, text: async () => '{}'})
    .mockResolvedValueOnce({ok: true, status: 200, text: async () => JSON.stringify(account)});
  const client = new SessionClient(send);
  client.account = account;
  client.onPermissionsChanged = jest.fn();
  await expect(client.request('/api/users')).rejects.toMatchObject({status: 403});
  expect(client.onPermissionsChanged).not.toHaveBeenCalled();
});

test('an expired write clears identity, notifies navigation once and never repeats the write', async () => {
  const send = jest.fn().mockResolvedValue({ok:false,status:401,text:async()=>'{}'});
  const client = new SessionClient(send);
  client.account = {csrfToken:'bound'};
  client.onExpiry = jest.fn();
  await expect(client.request('/api/v1/sessions/one/abort','POST',{})).rejects.toMatchObject({status:401});
  expect(client.account).toBeNull();
  expect(client.onExpiry).toHaveBeenCalledTimes(1);
  expect(send).toHaveBeenCalledTimes(1);
});
