"""In-memory upgrades only. No services, runtime credentials or vendor connections."""
import unittest
from unittest.mock import patch

import demo


class Catalog:
    def __init__(self):
        self.providers = {}
        self.models = {}
        self.writes = 0

    def __call__(self, path, data=None, method=None):
        if data is None:
            return {'models?includeFixtures=true': list(self.models.values()),
                    'providers?includeFixtures=true': list(self.providers.values())}[path]
        if 'apiKey' in data:
            raise AssertionError('Local setup must not send credentials.')
        self.writes += 1
        if path == 'providers':
            if data['baseUrl'] != demo.LOCAL_URL:
                raise AssertionError('Non-local channel')
            pid = len(self.providers) + 1
            self.providers[pid] = dict(data, id=pid, cancellationMode='UNVERIFIED', inputMeter='CONSERVATIVE')
            return self.providers[pid]
        if path == 'models':
            mid = len(self.models) + 1
            self.models[mid] = dict(data, id=mid, routes=[], pricing=None)
            return self.models[mid]
        area, ident, action = path.split('/')
        ident = int(ident)
        if (area, action, method) == ('providers', 'stream-policy', 'PATCH'):
            self.providers[ident].update(data)
        elif (area, action) == ('models', 'routes'):
            self.models[ident]['routes'].append(data)
        elif (area, action) == ('models', 'pricing'):
            self.models[ident]['pricing'] = data
        else:
            raise AssertionError(path)


class LocalCatalog(unittest.TestCase):
    def test_upgrades_existing_fixture_volume_and_preserves_custom_prices(self):
        api = Catalog()
        with patch.object(demo, 'CHANNELS', {}):
            demo.install_catalog(api)
        old = {m['name']: m['id'] for m in api.models.values()}
        demo.install_catalog(api)
        models = {m['name']: m for m in api.models.values()}
        self.assertEqual({name: models[name]['id'] for name in old}, old)
        self.assertEqual(set(models) - old.keys(), {'glm-4-flashx-250414', 'qwen-flash', 'spark-x2.6'})
        for model, provider in demo.CHANNELS.items():
            route, = models[model]['routes']
            local = api.providers[route['providerId']]
            self.assertEqual((route['upstreamModel'], local['name']), (model, provider))
            self.assertEqual((local['cancellationMode'], local['inputMeter']), ('DISCONNECT', 'MOCK_UTF8'))
        models['qwen-flash']['pricing']['inputPerMillion'] = '4'
        models['qwen-flash']['routes'].append({'providerId': 1, 'upstreamModel': 'custom-fallback'})
        before = api.writes
        demo.install_catalog(api)
        self.assertEqual(before, api.writes)
        self.assertEqual(models['qwen-flash']['pricing']['inputPerMillion'], '4')
        self.assertEqual(len(models['qwen-flash']['routes']), 2)

    def test_partial_setup_recovers_without_duplicating_routes(self):
        api = Catalog()
        demo.install_catalog(api)
        api.models[1]['pricing'] = None
        api.models[2]['routes'] = []
        before = api.writes
        demo.install_catalog(api)
        self.assertEqual(api.writes - before, 2)
        self.assertEqual(len(api.models[1]['routes']), 1)
        self.assertEqual(len(api.models[2]['routes']), 1)

    def test_refuses_a_repointed_provider_or_model(self):
        api = Catalog()
        demo.install_catalog(api)
        before = api.writes
        api.providers[1]['baseUrl'] = 'https://supplier.invalid/v1'
        with self.assertRaises(RuntimeError):
            demo.install_catalog(api)
        api.providers[1]['baseUrl'] = demo.LOCAL_URL
        api.models[1]['routes'][0]['providerId'] = 2
        with self.assertRaises(RuntimeError):
            demo.install_catalog(api)
        self.assertEqual(before, api.writes)


if __name__ == '__main__':
    unittest.main()
