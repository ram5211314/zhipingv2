const target = db.getSiblingDB('zhiping')
target.createUser({
  user: 'drafts',
  pwd: process.env.MONGO_APP_PASSWORD,
  roles: [{ role: 'readWrite', db: 'zhiping' }]
})
