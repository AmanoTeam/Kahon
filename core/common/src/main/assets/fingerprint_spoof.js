
(function () {
  'use strict';

  if (!('chrome' in window)) {
    window.chrome = {
      app: {
        isInstalled: false,
        InstallState: {
          DISABLED: 'disabled',
          INSTALLED: 'installed',
          NOT_INSTALLED: 'not_installed'
        },
        RunningState: {
          CANNOT_RUN: 'cannot_run',
          READY_TO_RUN: 'ready_to_run',
          RUNNING: 'running'
        }
      },
      runtime: {},
      loadTimes: function () { return {}; },
      csi: function () { return {}; }
    };
  }

  if (!('Notification' in window)) {
    window.Notification = Object.assign(
      function Notification() {
        throw new TypeError('Illegal constructor');
      },
      {
        permission: 'default',
        maxActions: 2,
        requestPermission: function () {
          return Promise.resolve('default');
        }
      }
    );
  }

  if (!('PushManager' in window)) {
    window.PushManager = Object.assign(
      function PushManager() {
        throw new TypeError('Illegal constructor');
      },
      {
        prototype: {
          getSubscription: function () {
            return Promise.resolve(null);
          },
          permissionState: function () {
            return Promise.resolve('denied');
          },
          subscribe: function () {
            return Promise.reject(
              new DOMException('Permission denied', 'NotAllowedError')
            );
          }
        }
      }
    );
  }

  if (!('share' in navigator)) {
    Navigator.prototype.share = function () {
      return Promise.resolve();
    };
  }

  if (!('canShare' in navigator)) {
    Navigator.prototype.canShare = function () {
      return false;
    };
  }
})();

