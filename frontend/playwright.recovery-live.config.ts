import {defineConfig} from '@playwright/test';
// Every test has its own manager, runner and game, so they run at the same time.
export default defineConfig({testDir:'./recovery-live-tests',outputDir:process.env.SM_RECOVERY_HOME+'/results',fullyParallel:true,workers:Number(process.env.SM_RECOVERY_WORKERS||5),reporter:'list',timeout:300000,expect:{timeout:20000},
 use:{ignoreHTTPSErrors:true,viewport:{width:1440,height:1000},actionTimeout:20000}});
