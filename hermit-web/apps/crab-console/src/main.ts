import { boot } from '@shared/boot'
import { CONCH_ICON_LOADER } from '@shared/conch-icon'
import { conchIconLoader } from './api'
import { router } from './router'

boot(router, (app) => {
  app.provide(CONCH_ICON_LOADER, conchIconLoader)
})
