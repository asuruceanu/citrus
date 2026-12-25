export const users = `
<div class="wrap">
  <div class="crumb">
    <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
      <path d="M12 3l8 3v5c0 5-4 8-8 10-4-2-8-5-8-10V6z M9 12l2 2 4-4"></path></svg
    >Administration <span aria-hidden="true">/</span> <b>Users</b>
  </div>
  <h1>User Management</h1>
  <ctd-navigation></ctd-navigation>
  <section class="card" aria-label="User directory">
    <div class="cardhead">
      <div class="seg" role="group" aria-label="Filter by activation"></div>
      <div class="filters">
        <label class="search">
          <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
            <path d="M17 17l4 4 M18 11a7 7 0 1 1-14 0 7 7 0 1 1 14 0"></path>
          </svg>
          <input type="search" id="search" aria-label="Search users" placeholder="Search users…"
        /></label>
        <label class="selectwrap">
          <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
            <path d="M3 7h7 M15 7h6 M3 17h12 M20 17h1 M10 4v6 M16 14v6"></path>
          </svg>
          <select id="role" aria-label="Filter by role">
            <option value="">All roles</option>
            <option>Admin</option>
            <option>Maintainer</option>
            <option>Member</option>
          </select></label
        >
      </div>
    </div>
    <table>
      <thead>
        <tr>
          <th scope="col">User</th>
          <th scope="col">Role</th>
          <th scope="col">Status</th>
          <th scope="col">Sign-in method</th>
          <th scope="col">
            <span class="sr">Actions</span>
          </th>
        </tr>
      </thead>
      <tbody></tbody>
    </table>
    <div class="empty" hidden="">
      No matching users<br />
      <button class="act" id="clear">Clear filters</button>
    </div>
    <div class="cardfoot" role="status"></div>
  </section>
</div>
<dialog aria-labelledby="dialogTitle">
  <form>
    <header>
      <h2 id="dialogTitle">Edit user</h2>
      <button class="close" type="button" aria-label="Close">×</button>
    </header>
    <p id="email"></p>
    <div class="pair">
      <label>First name<input name="firstName" /></label>
      <label>Last name<input name="lastName" /></label>
    </div>
    <label
      >Role<select name="role">
        <option>Member</option>
        <option>Maintainer</option>
        <option>Admin</option>
      </select></label
    >
    <label
      >Status<select name="active">
        <option>Active</option>
        <option>Inactive</option>
      </select></label
    >
    <footer>
      <button type="button" class="act cancel">Cancel</button>
      <button class="act primary">Save changes</button>
    </footer>
  </form>
</dialog>
`;

export const providers = `
<div class="wrap">
  <div class="crumb">
    <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
      <path d="M12 3l8 3v5c0 5-4 8-8 10-4-2-8-5-8-10V6z M9 12l2 2 4-4"></path></svg
    >Administration <span aria-hidden="true">/</span> <b>Providers</b>
  </div>
  <h1>Authentication Providers</h1>
  <ctd-navigation></ctd-navigation>
  <div class="providers">
    <section class="card" aria-labelledby="local-title">
      <header class="provider-head">
        <div class="mark local">
          <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
            <path d="M14 10a4 4 0 1 1 8 0 4 4 0 0 1-8 0 M14 12L4 21H2v-4l9-8"></path>
          </svg>
        </div>
        <div class="provider-name">
          <h2 id="local-title">Username and password</h2>
          <p>Team members sign in with their CTD account.</p>
        </div>
        <span class="pill role-admin">Default provider</span>
      </header>
      <div class="provider-row">
        <div>
          <label for="signup">Allow local sign-up</label>
          <p id="signup-help">Show Sign up on Login and accept new Member registrations.</p>
        </div>
        <input
          class="switch"
          id="signup"
          name="registration"
          type="checkbox"
          role="switch"
          aria-describedby="signup-help"
          checked=""
        />
      </div>
    </section>
    <section class="card" aria-labelledby="github-title">
      <header class="provider-head">
        <div class="mark">
          <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
            <path
              d="M9 19c-4 1-5-2-6-2 M16 22v-3c0-1-.3-2-1-2 3-.4 6-1.5 6-6 0-1.5-.5-2.6-1.4-3.6.2-.8.3-2-.2-3.2-1.5-.1-2.8.7-3.5 1.3a13 13 0 0 0-7 0C7.5 4.5 6.4 4 5 4.2c-.6 1.2-.5 2.5-.2 3.3A5.5 5.5 0 0 0 3.5 11c0 4.5 2.7 5.7 5.7 6-.6.6-.9 1.3-.9 2v3"
            ></path>
          </svg>
        </div>
        <div class="provider-name">
          <h2 id="github-title">GitHub</h2>
          <p>Let team members sign in with their GitHub account.</p>
        </div>
        <span id="state" class="pill status">Disabled</span>
      </header>
      <div class="provider-row">
        <div>
          <strong>OAuth app settings</strong>
          <p id="summary">Client credentials haven’t been configured.</p>
        </div>
        <button class="act" id="configure" aria-expanded="false" aria-controls="editor">
          <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
            <path d="M4 20l4-1 11-11-3-3L5 16z M14 7l3 3"></path></svg
          >Configure
        </button>
      </div>
      <form id="editor" hidden="" novalidate="" autocomplete="off">
        <div class="enable">
          <div>
            <label for="enabled">Enable GitHub sign-in</label>
            <p>Offer GitHub on Login and Registration.</p>
          </div>
          <input class="switch" type="checkbox" role="switch" id="enabled" name="enabled" />
        </div>
        <div class="fields">
          <label
            >Client ID<input
              id="clientId"
              name="clientId"
              type="text"
              placeholder="OAuth app client ID"
              spellcheck="false"
          /></label>
          <label
            >Client secret<input
              id="secret"
              name="clientSecret"
              type="password"
              placeholder="Enter a new client secret"
              autocomplete="new-password" />
            <small id="secretHint"></small
          ></label>
        </div>
        <div id="clearRow" hidden="">
          <label class="clear-check">
            <input id="clear" name="clearSecret" type="checkbox" /> Clear saved secret and disable
            GitHub</label
          >
        </div>
        <label class="org"
          >Allowed organizations
          <input
            id="orgs"
            name="organizations" data-api-field="allowedOrganizations"
            type="text"
            placeholder="e.g. citrus-team, quality-engineering"
            aria-describedby="org-help"
        /></label>
        <p id="org-help">Separate names with commas. Leave empty to allow any eligible GitHub account.</p>
        <div class="callback">
          <strong>Callback URL</strong>
          <div>
            <code id="url"></code>
            <button class="act" id="copy" type="button">Copy URL</button>
          </div>
        </div>
        <p id="warning" class="notice" hidden="">
          Saving this change will block new and in-progress GitHub sign-ins. Existing sessions stay signed in.
        </p>
        <p id="error" role="alert" hidden=""></p>
        <footer>
          <button class="act" id="cancel" type="button">Cancel</button>
          <button type="submit" class="act primary">Save GitHub settings</button>
        </footer>
      </form>
    </section>
    <p class="feedback" role="status"></p>
  </div>
</div>
<dialog aria-labelledby="confirm-heading">
  <h2 id="confirm-heading">Clear the saved secret?</h2>
  <p>This will remove the client secret and disable GitHub sign-in.</p>
  <footer>
    <button class="act" id="back">Keep editing</button>
    <button class="act primary" id="confirm">Clear secret and save</button>
  </footer>
</dialog>
`;

export const provisioners = `
<div class="wrap">
  <div class="crumb">
    <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
      <path d="M12 3l8 3v5c0 5-4 8-8 10-4-2-8-5-8-10V6z M9 12l2 2 4-4"></path></svg
    >Administration <span aria-hidden="true">/</span> <b>Pool credentials</b>
  </div>
  <div class="heading-line">
    <h1>Pool credentials</h1>
    <button class="act primary" id="issue"><span aria-hidden="true">＋</span> Issue credential</button>
  </div>
  <ctd-navigation></ctd-navigation>
  <section class="card" aria-label="Pool credentials">
    <div class="cardhead">
      <div class="seg" role="group" aria-label="Filter credentials by status"></div>
      <label class="search">
        <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
          <path d="M17 17l4 4 M18 11a7 7 0 1 1-14 0 7 7 0 1 1 14 0"></path>
        </svg>
        <input type="search" id="query" placeholder="Search by ID" aria-label="Search by client ID or key ID"
      /></label>
    </div>
    <div class="columns cap" aria-hidden="true">
      <span>Credential</span>
      <span>Pool access</span>
      <span>Issued by</span>
      <span>Status</span>
      <span></span>
    </div>
    <div id="rows"></div>
    <div class="empty" hidden="">
      <span class="empty-message">No matching credentials</span><br />
      <button class="act" id="reset">Clear filters</button>
    </div>
    <div class="cardfoot" role="status"></div>
  </section>
</div>
<dialog id="creator" aria-labelledby="createTitle">
  <form id="issueform">
    <header>
      <h2 id="createTitle">Issue pool credential</h2>
    </header>
    <fieldset>
      <legend>Credential type</legend>
      <label class="choice">
        <input type="radio" name="kind" value="provisioner" checked="" />
        <span><b>Provisioner</b><span>Creates and edits its pools and issues worker keys.</span></span>
      </label>
      <label class="choice">
        <input type="radio" name="kind" value="autoscaler" />
        <span><b>Autoscaler key</b><span>Reads demand for its pools. Cannot change anything.</span></span>
      </label>
    </fieldset>
    <p data-kind="provisioner">Choose the worker pools this provisioner can manage.</p>
    <label
      >Credential label<input name="name" placeholder="e.g. Release provisioner" required=""
    /></label>
    <fieldset name="poolIds" tabindex="-1">
      <legend>Existing worker pools</legend>
      <div id="choices"></div>
    </fieldset>
    <label data-kind="provisioner"
      >Reserve new pool names<input
        name="poolNames"
        placeholder="e.g. nightly-linux, nightly-macos"
        aria-describedby="nameHelp"
    /></label>
    <small id="nameHelp" data-kind="provisioner"
      >Separate exact names with commas. Each reservation allows the provisioner to create that pool.</small
    >
    <p role="alert" id="validation" hidden=""></p>
    <footer>
      <button type="button" class="act" data-dismiss="">Cancel</button>
      <button class="act primary">Issue credential</button>
    </footer>
  </form>
</dialog>
<dialog id="reveal" aria-labelledby="revealTitle">
  <h2 id="revealTitle">Credential issued</h2>
  <p data-kind="provisioner">Save the client ID and secret for your provisioner. The secret is shown once.</p>
  <p data-kind="autoscaler">Save this key for your autoscaler. It is shown once.</p>
  <div class="values">
    <strong><span data-kind="provisioner">Client ID</span><span data-kind="autoscaler">Key ID</span></strong>
    <code id="newId"></code>
    <strong><span data-kind="provisioner">Client secret</span><span data-kind="autoscaler">Key</span></strong>
    <code id="newSecret"></code>
  </div>
  <div role="status" id="copyStatus"></div>
  <footer>
    <button class="act" id="copy">
      <span data-kind="provisioner">Copy secret</span><span data-kind="autoscaler">Copy key</span>
    </button>
    <button class="act primary" data-dismiss="">Done</button>
  </footer>
</dialog>
<dialog id="confirm" aria-labelledby="revokeTitle">
  <h2 id="revokeTitle">Revoke credential?</h2>
  <div class="values" id="target"></div>
  <p data-kind="provisioner">
    Revoking ends this provisioner’s access immediately, including its issued tokens. Existing worker
    registration keys keep their access.
  </p>
  <p data-kind="autoscaler">The autoscaler loses access immediately. Running workers are not affected.</p>
  <footer>
    <button class="act" data-dismiss="">Cancel</button>
    <button class="act destructive" id="revoke">Revoke credential</button>
  </footer>
</dialog>
`;

export const profile = `
<div class="wrap">
  <div class="crumb">
    <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
      <path d="M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0 M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2"></path></svg
    >Account <span aria-hidden="true">/</span> <b>Profile</b>
  </div>
  <h1>Profile</h1>
  <ctd-navigation></ctd-navigation>
  <section class="card profile" aria-label="Personal profile">
    <header class="identity">
      <div class="monogram" aria-hidden="true"></div>
      <div class="identity-text">
        <h2 id="display-name"></h2>
        <span class="pill role-admin"></span>
      </div>
    </header>
    <form id="profile-form">
      <div class="fields">
        <label class="email"
          >Sign-in email<span class="read-field">
            <svg aria-hidden="true" class="ico" viewBox="0 0 24 24">
              <path d="M5 10h14v10H5z M8 10V7a4 4 0 0 1 8 0v3"></path>
            </svg>
            <input name="email" type="email" readonly="" aria-describedby="readonly-email"
          /></span>
          <small id="readonly-email">Read-only</small></label
        >
        <div class="names">
          <label>First name<input id="first" name="firstName" autocomplete="given-name" /></label>
          <label>Last name<input id="last" name="lastName" autocomplete="family-name" /></label>
        </div>
      </div>
      <footer class="actions">
        <span id="feedback" role="status" aria-live="polite"></span>
        <div>
          <button type="button" class="act" id="cancel" hidden="">Cancel</button>
          <button type="submit" class="act primary" id="save" disabled="">Save changes</button>
        </div>
      </footer>
    </form>
  </section>
</div>
`;

export const password = `
<div class="wrap">
  <div class="crumb">
    <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
      <path d="M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0 M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2"></path></svg
    >Account <span aria-hidden="true">/</span> <b>Change password</b>
  </div>
  <h1>Change password</h1>
  <ctd-navigation></ctd-navigation>
  <section class="card password-card" aria-label="Local account password">
    <header class="identity">
      <div class="monogram" aria-hidden="true">
        <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
          <path d="M14 10a4 4 0 1 1 8 0 4 4 0 0 1-8 0 M14 12L4 21H2v-4l9-8"></path>
        </svg>
      </div>
      <div>
        <h2>Local password</h2>
        <p></p>
      </div>
    </header>
    <form id="change-form" novalidate="">
      <div class="password-fields">
        <div class="password-field">
          <label for="current">Current password</label>
          <div class="password-control">
            <input
              id="current"
              name="currentPassword"
              type="password"
              autocomplete="current-password"
              aria-describedby="current-error"
              required=""
            />
            <button
              type="button"
              class="visibility"
              data-for="current"
              aria-label="Show current password"
              aria-controls="current"
            ></button>
          </div>
          <p id="current-error" class="field-error" hidden=""></p>
        </div>
        <div class="password-field">
          <label for="replacement">New password</label>
          <div class="password-control">
            <input
              id="replacement"
              name="newPassword"
              type="password"
              autocomplete="new-password"
              aria-describedby="replacement-error length-hint"
              required=""
            />
            <button
              type="button"
              class="visibility"
              data-for="replacement"
              aria-label="Show new password"
              aria-controls="replacement"
            ></button>
          </div>
          <small id="length-hint"></small>
          <p id="replacement-error" class="field-error" hidden=""></p>
        </div>
        <div class="password-field">
          <label for="confirmation">Confirm new password</label>
          <div class="password-control">
            <input
              id="confirmation"
              name="confirmPassword"
              type="password"
              autocomplete="new-password"
              aria-describedby="confirmation-error"
              required=""
            />
            <button
              type="button"
              class="visibility"
              data-for="confirmation"
              aria-label="Show confirm new password"
              aria-controls="confirmation"
            ></button>
          </div>
          <p id="confirmation-error" class="field-error" hidden=""></p>
        </div>
      </div>
      <footer class="actions">
        <span id="feedback" role="status" aria-live="polite"></span>
        <div>
          <button type="button" class="act" id="cancel" hidden="">Cancel</button>
          <button type="submit" class="act primary" id="save" disabled="">Change password</button>
        </div>
      </footer>
    </form>
  </section>
</div>
`;

export const credentials = `
<div class="wrap">
  <div class="crumb">
    <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
      <path d="M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0 M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2"></path></svg
    >Account <span aria-hidden="true">/</span> <b>API credentials</b>
  </div>
  <div class="title-line">
    <h1>API credentials</h1>
    <button class="act primary" id="create"><span aria-hidden="true">＋</span> Create credential</button>
  </div>
  <ctd-navigation></ctd-navigation>
  <section class="card ledger" aria-label="Your credentials">
    <header class="cardhead">
      <h2>Your credentials</h2>
      <label class="search">
        <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
          <path d="M17 17l4 4 M18 11a7 7 0 1 1-14 0 7 7 0 1 1 14 0"></path>
        </svg>
        <input
          type="search"
          id="query"
          aria-label="Search by name or client ID"
          placeholder="Search by name or client ID"
      /></label>
    </header>
    <div class="entry headings" aria-hidden="true">
      <span>Credential</span>
      <span>Permissions</span>
      <span>Expiry</span>
      <span>Actions</span>
    </div>
    <div id="rows"></div>
    <div class="empty" hidden="">
      <span class="empty-message">No matching credentials</span><br />
      <button class="act" id="reset">Clear search</button>
    </div>
    <div class="cardfoot" role="status"></div>
  </section>
</div>
<dialog id="creator" aria-labelledby="create-title">
  <form id="create-form">
    <h2 id="create-title">Create API credential</h2>
    <p>This credential inherits your current account permissions.</p>
    <label
      >Credential name<input
        id="name"
        name="name"
        required=""
        placeholder="e.g. Release pipeline"
    /></label>
    <label
      >Expiry (optional)<input
        id="expiry"
        name="expiresAt"
        type="datetime-local"
        aria-describedby="expiry-help"
    /></label>
    <p id="expiry-help">Leave empty for no expiry. Times are local to your browser.</p>
    <p id="invalid" role="alert" hidden=""></p>
    <footer>
      <button class="act" type="button" data-close="">Cancel</button>
      <button class="act primary">Create credential</button>
    </footer>
  </form>
</dialog>
<dialog id="decision" aria-labelledby="action-title">
  <h2 id="action-title"></h2>
  <div class="details-box">
    <strong id="target-name"></strong>
    <code id="target-id"></code>
  </div>
  <p id="impact"></p>
  <footer>
    <button class="act" data-close="">Cancel</button>
    <button id="confirm" class="act"></button>
  </footer>
</dialog>
<dialog id="reveal" aria-labelledby="reveal-title">
  <h2 id="reveal-title"></h2>
  <p>Save this client secret now. It is shown once.</p>
  <div class="details-box">
    <small>Client ID</small>
    <code id="new-id"></code>
    <small>Client secret</small>
    <code id="secret"></code>
  </div>
  <span role="status" id="copy-status"></span>
  <footer>
    <button class="act" id="copy">Copy secret</button>
    <button class="act primary" data-close="">Done</button>
  </footer>
</dialog>
`;

export const logout = `
<div class="wrap">
  <div class="crumb">
    <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
      <path d="M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0 M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2"></path></svg
    >Account <span aria-hidden="true">/</span> <b>Sign out</b>
  </div>
  <h1>Sign out</h1>
  <ctd-navigation></ctd-navigation>
  <section class="card session-card" aria-labelledby="question">
    <header class="identity">
      <div class="monogram" aria-hidden="true">
        <svg viewBox="0 0 24 24" class="ico">
          <path d="M11 4H5a1 1 0 0 0-1 1v14a1 1 0 0 0 1 1h6 M10 12h11m-4-4 4 4-4 4"></path>
        </svg>
      </div>
      <div>
        <h2 id="question">Sign out of this browser?</h2>
        <p>You’ll need to sign in again to open your dashboard here.</p>
      </div>
    </header>
    <div class="session-account">
      <span class="portrait" aria-hidden="true"></span>
      <div>
        <strong></strong>
        <small></small>
      </div>
    </div>
    <form class="actions">
      <div>
        <a class="act" id="cancel" href="#profile">Cancel</a>
        <button class="act primary" id="signout" type="submit">Sign out</button>
      </div>
    </form>
  </section>
</div>
`;

export const login = `
<section class="card login-card" aria-labelledby="title">
  <header class="login-intro">
    <svg class="routing" viewBox="0 0 160 90" fill="none" aria-hidden="true">
      <g class="trace" stroke="currentColor" stroke-width="1.6">
        <path d="M10 45h35c27 0 24-29 57-29h51 M45 45h108 M45 45c27 0 24 29 57 29h51"></path>
      </g>
      <g fill="currentColor">
        <rect x="5" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="12" width="8" height="8" rx="2"></rect>
        <rect x="137" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="70" width="8" height="8" rx="2"></rect>
      </g>
    </svg>
    <div class="login-symbol" aria-hidden="true">
      <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
        <path d="M14 10a4 4 0 1 1 8 0 4 4 0 0 1-8 0 M14 12L4 21H2v-4l9-8"></path>
      </svg>
    </div>
    <h1 id="title">Sign in to your dashboard</h1>
  </header>
  <div class="login-fields">
    <p class="alert" id="alert" role="alert" hidden=""></p>
    <form id="login">
      <label id="email-label" for="email">Email</label>
      <div class="control">
        <input
          id="email"
          name="username"
          type="email"
          autocomplete="username"
          placeholder="you@example.org"
          required=""
        />
      </div>
      <div class="fieldline">
        <label for="password">Password</label>
        <a href="#recovery" id="forgot">Forgot password?</a>
      </div>
      <div class="control">
        <input type="password" name="password" id="password" autocomplete="current-password" required="" />
        <button
          type="button"
          class="visibility"
          id="eye"
          aria-label="Show password"
          aria-controls="password"
        ></button>
      </div>
      <label class="remember">
        <input type="checkbox" id="remember" name="rememberMe" checked="" />Keep me signed in</label
      >
      <button class="act primary" type="submit">Sign in <span aria-hidden="true">→</span></button>
    </form>
    <div class="secondary-method" id="github-method" hidden="">
      <div class="divider">or</div>
      <button class="act" id="github">
        <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
          <path
            d="M9 19c-4 1-5-2-6-2 M16 22v-3c0-1-.3-2-1-2 3-.4 6-1.5 6-6 0-1.5-.5-2.6-1.4-3.6.2-.8.3-2-.2-3.2-1.5-.1-2.8.7-3.5 1.3a13 13 0 0 0-7 0C7.5 4.5 6.4 4 5 4.2c-.6 1.2-.5 2.5-.2 3.3A5.5 5.5 0 0 0 3.5 11c0 4.5 2.7 5.7 5.7 6-.6.6-.9 1.3-.9 2v3"
          ></path></svg
        >Continue with GitHub
      </button>
    </div>
  </div>
  <p class="signup-line" id="signup-line">
    New to this dashboard? <a href="#register" id="signup">Sign up</a>
  </p>
</section>
`;

export const register = `
<section class="card login-card" aria-labelledby="title">
  <header class="login-intro">
    <svg class="routing" viewBox="0 0 160 90" fill="none" aria-hidden="true">
      <g class="trace" stroke="currentColor" stroke-width="1.6">
        <path d="M10 45h35c27 0 24-29 57-29h51 M45 45h108 M45 45c27 0 24 29 57 29h51"></path>
      </g>
      <g fill="currentColor">
        <rect x="5" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="12" width="8" height="8" rx="2"></rect>
        <rect x="137" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="70" width="8" height="8" rx="2"></rect>
      </g>
    </svg>
    <div class="login-symbol" aria-hidden="true">
      <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
        <path d="M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0 M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2"></path>
      </svg>
    </div>
    <h1 id="title">Create your account</h1>
  </header>
  <div id="registration">
    <form class="login-fields" id="signup-form" novalidate="">
      <div class="entry">
        <label for="email">Email</label>
        <div class="control">
          <input
            id="email"
            name="email"
            type="email"
            autocomplete="email"
            required=""
            placeholder="you@example.org"
            aria-describedby="email-error"
          />
        </div>
        <small class="error" id="email-error" hidden=""></small>
      </div>
      <div class="name-pair">
        <div class="entry">
          <label for="first">First name <span>(optional)</span></label>
          <div class="control">
            <input id="first" name="firstName" autocomplete="given-name" />
          </div>
        </div>
        <div class="entry">
          <label for="last">Last name <span>(optional)</span></label>
          <div class="control">
            <input id="last" name="lastName" autocomplete="family-name" />
          </div>
        </div>
      </div>
      <div class="entry">
        <label for="password">Password</label>
        <div class="control">
          <input
            id="password"
            name="password"
            type="password"
            autocomplete="new-password"
            required=""
            aria-describedby="length-hint password-error"
          />
          <button type="button" class="visibility" data-field="password" aria-controls="password"></button>
        </div>
        <small id="length-hint"></small>
        <small class="error" id="password-error" hidden=""></small>
      </div>
      <div class="entry">
        <label for="confirm">Confirm password</label>
        <div class="control">
          <input
            id="confirm"
            name="confirmPassword"
            type="password"
            autocomplete="new-password"
            required=""
            aria-describedby="confirm-error"
          />
          <button type="button" class="visibility" data-field="confirm" aria-controls="confirm"></button>
        </div>
        <small class="error" id="confirm-error" hidden=""></small>
      </div>
      <button class="act primary" type="submit">Create account <span aria-hidden="true">→</span></button>
      <div id="github-method" hidden="">
        <div class="divider">or</div>
        <button class="act" type="button" id="github">
          <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
            <path
              d="M9 19c-4 1-5-2-6-2 M16 22v-3c0-1-.3-2-1-2 3-.4 6-1.5 6-6 0-1.5-.5-2.6-1.4-3.6.2-.8.3-2-.2-3.2-1.5-.1-2.8.7-3.5 1.3a13 13 0 0 0-7 0C7.5 4.5 6.4 4 5 4.2c-.6 1.2-.5 2.5-.2 3.3A5.5 5.5 0 0 0 3.5 11c0 4.5 2.7 5.7 5.7 6-.6.6-.9 1.3-.9 2v3"
            ></path></svg
          >Continue with GitHub
        </button>
        <label class="remember"> <input type="checkbox" id="remember" />Keep me signed in with GitHub</label>
      </div>
    </form>
    <p class="signup-line">Already have an account? <a class="login-link" href="#login">Sign in</a></p>
  </div>
  <section class="login-fields" id="success" hidden="" aria-labelledby="result-title">
    <h2 id="result-title" tabindex="-1">Default API Credential</h2>
    <p class="success-help">Your Member account is active. Save the client secret now. It is shown once.</p>
    <dl class="values">
      <dt>Client ID</dt>
      <dd>
        <code id="identifier"></code>
      </dd>
      <dt>Client secret</dt>
      <dd>
        <code id="secret"></code>
      </dd>
    </dl>
    <button class="act" id="copy" type="button">Copy secret</button>
    <p id="copy-feedback" role="status"></p>
    <a class="act primary login-link" href="#login">Continue to sign in <span aria-hidden="true">→</span></a>
  </section>
</section>
`;

export const setup = `
<section class="card login-card" aria-labelledby="title">
  <header class="login-intro">
    <svg class="routing" viewBox="0 0 160 90" fill="none" aria-hidden="true">
      <g class="trace" stroke="currentColor" stroke-width="1.6">
        <path d="M10 45h35c27 0 24-29 57-29h51 M45 45h108 M45 45c27 0 24 29 57 29h51"></path>
      </g>
      <g fill="currentColor">
        <rect x="5" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="12" width="8" height="8" rx="2"></rect>
        <rect x="137" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="70" width="8" height="8" rx="2"></rect>
      </g>
    </svg>
    <div class="login-symbol" aria-hidden="true">
      <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
        <path d="M12 3l8 3v5c0 5-4 8-8 10-4-2-8-5-8-10V6z M9 12l2 2 4-4"></path>
      </svg>
    </div>
    <h1 id="title">Welcome to Citrus Test Distribution</h1>
    <p id="intro">Create the first administrator account for your team’s dashboard.</p>
  </header>
  <div id="registration">
    <form class="login-fields" id="signup-form" novalidate="">
      <div class="entry">
        <label for="email">Email</label>
        <div class="control">
          <input
            id="email"
            name="email"
            type="email"
            autocomplete="email"
            required=""
            placeholder="you@example.org"
            aria-describedby="email-error"
          />
        </div>
        <small class="error" id="email-error" hidden=""></small>
      </div>
      <div class="name-pair">
        <div class="entry">
          <label for="first">First name <span>(optional)</span></label>
          <div class="control">
            <input id="first" name="firstName" autocomplete="given-name" />
          </div>
        </div>
        <div class="entry">
          <label for="last">Last name <span>(optional)</span></label>
          <div class="control">
            <input id="last" name="lastName" autocomplete="family-name" />
          </div>
        </div>
      </div>
      <div class="entry">
        <label for="password">Password</label>
        <div class="control">
          <input
            id="password"
            name="password"
            type="password"
            autocomplete="new-password"
            required=""
            aria-describedby="length-hint password-error"
          />
          <button type="button" class="visibility" data-field="password" aria-controls="password"></button>
        </div>
        <small id="length-hint"></small>
        <small class="error" id="password-error" hidden=""></small>
      </div>
      <div class="entry">
        <label for="confirm">Confirm password</label>
        <div class="control">
          <input
            id="confirm"
            name="confirmPassword"
            type="password"
            autocomplete="new-password"
            required=""
            aria-describedby="confirm-error"
          />
          <button type="button" class="visibility" data-field="confirm" aria-controls="confirm"></button>
        </div>
        <small class="error" id="confirm-error" hidden=""></small>
      </div>
      <button class="act primary" type="submit">
        Create administrator <span aria-hidden="true">→</span>
      </button>
    </form>
  </div>
  <section class="login-fields" id="success" hidden="" aria-labelledby="result-title">
    <h2 id="result-title" tabindex="-1">Default API Credential</h2>
    <p class="success-help">
      Your administrator account is active. Copy this secret before continuing to Login.
    </p>
    <p class="credential-meta">Account permissions · No expiry</p>
    <dl class="values">
      <dt>Client ID</dt>
      <dd>
        <code id="identifier"></code>
      </dd>
      <dt>Client secret</dt>
      <dd>
        <code id="secret"></code>
      </dd>
    </dl>
    <button class="act" id="copy" type="button">Copy secret</button>
    <p id="copy-feedback" role="status"></p>
    <a class="act primary login-link" href="#login">Continue to sign in <span aria-hidden="true">→</span></a>
  </section>
</section>
`;

export const recovery = `
<section class="card login-card" aria-labelledby="title">
  <header class="login-intro">
    <svg class="routing" viewBox="0 0 160 90" fill="none" aria-hidden="true">
      <g class="trace" stroke="currentColor" stroke-width="1.6">
        <path d="M10 45h35c27 0 24-29 57-29h51 M45 45h108 M45 45c27 0 24 29 57 29h51"></path>
      </g>
      <g fill="currentColor">
        <rect x="5" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="12" width="8" height="8" rx="2"></rect>
        <rect x="137" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="70" width="8" height="8" rx="2"></rect>
      </g>
    </svg>
    <div class="login-symbol" aria-hidden="true">
      <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
        <path d="M14 10a4 4 0 1 1 8 0 4 4 0 0 1-8 0 M14 12L4 21H2v-4l9-8"></path>
      </svg>
    </div>
    <h1 id="title">Forgot password?</h1>
  </header>
  <div class="recovery-body">
    <section aria-labelledby="local-title">
      <h2 id="local-title">Username and password</h2>
      <p>
        Ask a CTD administrator on your team to reset your password in User Management. Include these details
        in your request.
      </p>
      <div class="request-box">
        <div class="request-head">
          <h3>Administrator checklist</h3>
          <button type="button" class="act" id="copy">
            <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
              <path d="M9 8h11v13H9z M6 16H4V3h11v2"></path></svg
            >Copy checklist
          </button>
        </div>
        <dl id="checklist" tabindex="-1">
          <div>
            <dt>Account email</dt>
            <dd>Your CTD sign-in email</dd>
          </div>
          <div>
            <dt>CTD instance</dt>
            <dd id="instance"></dd>
          </div>
          <div>
            <dt>Access needed</dt>
            <dd>Reset my local account password</dd>
          </div>
        </dl>
        <p class="copy-feedback" role="status" aria-live="polite"></p>
      </div>
    </section>
    <section class="github-help" aria-labelledby="github-title">
      <div class="method-symbol" aria-hidden="true">
        <svg class="ico" aria-hidden="true" viewBox="0 0 24 24">
          <path
            d="M9 19c-4 1-5-2-6-2 M16 22v-3c0-1-.3-2-1-2 3-.4 6-1.5 6-6 0-1.5-.5-2.6-1.4-3.6.2-.8.3-2-.2-3.2-1.5-.1-2.8.7-3.5 1.3a13 13 0 0 0-7 0C7.5 4.5 6.4 4 5 4.2c-.6 1.2-.5 2.5-.2 3.3A5.5 5.5 0 0 0 3.5 11c0 4.5 2.7 5.7 5.7 6-.6.6-.9 1.3-.9 2v3"
          ></path>
        </svg>
      </div>
      <div>
        <h2 id="github-title">Sign in with GitHub?</h2>
        <p>Recover your account on GitHub, then return to CTD to sign in.</p>
        <a href="https://github.com/password_reset" target="_blank" rel="noopener noreferrer"
          >Recover on GitHub <span aria-hidden="true">↗</span>
          <span class="sr"> (opens in a new tab)</span></a
        >
      </div>
    </section>
  </div>
  <footer class="signup-line">
    <a id="login-link" href="#login"> <span aria-hidden="true">←</span> Return to login</a>
  </footer>
</section>
`;

export const resume = `
<section class="card login-card" aria-labelledby="title">
  <header class="login-intro">
    <svg class="routing" viewBox="0 0 160 90" fill="none" aria-hidden="true">
      <g class="trace" stroke="currentColor" stroke-width="1.6">
        <path d="M10 45h35c27 0 24-29 57-29h51 M45 45h108 M45 45c27 0 24 29 57 29h51"></path>
      </g>
      <g fill="currentColor">
        <rect x="5" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="12" width="8" height="8" rx="2"></rect>
        <rect x="137" y="41" width="8" height="8" rx="2"></rect>
        <rect x="114" y="70" width="8" height="8" rx="2"></rect>
      </g>
    </svg>
    <div class="login-symbol" aria-hidden="true">
      <svg class="ico" viewBox="0 0 24 24">
        <circle cx="12" cy="12" r="9"></circle>
        <path d="M12 7v5l3 2"></path>
      </svg>
    </div>
    <h1 id="title">Your session is paused</h1>
  </header>
  <div class="login-fields resume-body">
    <p>
      It's been 30 minutes since your last activity. This browser remembers you, so you can pick up where you
      left off.
    </p>
    <button class="act primary" id="resume" type="button">
      Resume session <span aria-hidden="true">→</span>
    </button>
  </div>
  <footer class="signup-line">
    <a id="login-link" href="#login">Sign in instead</a>
  </footer>
</section>
`;
