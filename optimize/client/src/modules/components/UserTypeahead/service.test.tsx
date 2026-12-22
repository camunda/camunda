import {shallow} from 'enzyme';

import {get} from 'request';

import {
  getItems,
  getSelectedIdentity,
  getUser,
  getUserId,
  identityToItem,
  itemToElement,
  searchIdentities,
} from './service';

jest.mock('request');
jest.mock('services', () => ({
  formatters: {
    getHighlightedText: jest.fn((text) => text),
  },
}));

describe('UserTypeahead service', () => {
  describe('searchIdentities', () => {
    it('should call the API and return the result', async () => {
      const mockResponse = {
        json: jest.fn().mockResolvedValue({total: 1, result: [{id: '1', name: 'John Doe'}]}),
      };
      (get as jest.Mock).mockResolvedValue(mockResponse);

      const result = await searchIdentities('John', false);

      expect(get).toHaveBeenCalledWith('api/identity/search', {
        terms: 'John',
        excludeUserGroups: false,
      });
      expect(result).toEqual({total: 1, result: [{id: '1', name: 'John Doe'}]});
    });
  });

  describe('getUser', () => {
    it('should call the API and return the user', async () => {
      const mockResponse = {json: jest.fn().mockResolvedValue({id: '1', name: 'John Doe'})};
      (get as jest.Mock).mockResolvedValue(mockResponse);

      const result = await getUser('1');

      expect(get).toHaveBeenCalledWith('api/identity/1');
      expect(result).toEqual({id: '1', name: 'John Doe'});
    });

    it('should encode the id so characters like # stay part of it', async () => {
      (get as jest.Mock).mockResolvedValue({json: jest.fn().mockResolvedValue({})});

      await getUser('alice#alerts@example.com');

      expect(get).toHaveBeenCalledWith('api/identity/alice%23alerts%40example.com');
    });
  });

  describe('getUserId', () => {
    it('should prefix the id with USER:', () => {
      expect(getUserId('123')).toBe('USER:123');
      expect(getUserId('USER:123')).toBe('USER:USER:123');
      expect(getUserId(null)).toBe('USER:null');
    });
  });

  describe('itemToElement', () => {
    it('should render a loading skeleton when item id is "loading"', () => {
      const wrapper = shallow(
        itemToElement({id: 'loading', label: 'Loading...', disabled: true}, '')
      );
      expect(wrapper.find('.cds--skeleton')).toExist();
    });

    it('should render the item with highlighted text', () => {
      const wrapper = shallow(
        itemToElement({id: '1', label: 'John Doe', subText: 'john@example.com'}, 'John')
      );
      expect(wrapper.text()).toBe('John Doejohn@example.com');
      expect(wrapper.find('span[id="1"]')).toExist();
    });
  });

  describe('getItems', () => {
    it('should return a loading item when loading is true', () => {
      const result = getItems(true, 'John', [], [], [], [], false);
      expect(result).toEqual([{id: 'loading', label: 'John', disabled: true}]);
    });

    it('should filter out selected identities and return formatted items', () => {
      const identities = [
        {id: '1', name: 'John Doe', email: 'john@example.com'},
        {id: '2', name: 'Jane Smith', email: 'jane@example.com'},
      ];
      const users = [{id: 'USER:1', identity: identities[0]!}];
      const result = getItems(false, 'John', identities, [], users, [], false);
      expect(result).toEqual([
        {id: 'USER:John', label: 'John', subText: null},
        {id: 'USER:2', label: 'Jane Smith', subText: 'jane@example.com'},
      ]);
    });

    it('should not offer the typed value again once it is added', () => {
      const users = [{id: 'USER:a', identity: {id: 'a', name: 'a'}}];
      const selected = [{id: 'USER:a', label: 'a', subText: null}];
      const result = getItems(false, 'a', [], selected, users, [], false);
      expect(result).toEqual(selected);
    });

    it('should still offer a typed value that is already a collection member', () => {
      const collectionUsers = [{id: 'USER:sara', identity: {id: 'sara', name: 'sara'}}];
      const result = getItems(false, 'sara', [], [], [], collectionUsers, false);
      expect(result).toEqual([{id: 'USER:sara', label: 'sara', subText: null}]);
    });
  });

  describe('identityToItem', () => {
    it('should convert an identity to an item', () => {
      const identity = {id: '1', name: 'John Doe', email: 'john@example.com'};
      const result = identityToItem(identity);
      expect(result).toEqual({
        id: 'USER:1',
        label: 'John Doe',
        subText: 'john@example.com',
      });
    });

    it('should show an entered email only once', () => {
      const identity = {
        id: 'jane@example.com',
        name: 'jane@example.com',
        email: 'jane@example.com',
      };
      const result = identityToItem(identity);
      expect(result).toEqual({
        id: 'USER:jane@example.com',
        label: 'jane@example.com',
        subText: null,
      });
    });
  });

  describe('getSelectedIdentity', () => {
    it('should return the selected identity if it exists', () => {
      const identities = [
        {id: '1', name: 'John Doe', email: 'john@example.com'},
        {id: '2', name: 'Jane Smith', email: 'jane@example.com'},
      ];
      const users = [{id: 'USER:1', identity: identities[0]!}];
      const result = getSelectedIdentity('USER:2', identities, users, []);
      expect(result).toEqual(identities[1]);
    });

    it('should return null if the selected identity does not exist', () => {
      const result = getSelectedIdentity('USER:3', [], [], []);
      expect(result).toEqual({id: '3'});
    });

    it('should keep the USER: prefix of an entered id that starts with it', () => {
      const [item] = getItems(false, 'USER:alice', [], [], [], [], false);
      expect(item).toEqual({id: 'USER:USER:alice', label: 'USER:alice', subText: null});

      const result = getSelectedIdentity(item!.id, [], [], []);
      expect(result).toEqual({id: 'USER:alice'});
    });

    it('should return null if id is null', () => {
      const result = getSelectedIdentity(null, [], [], []);
      expect(result).toBeUndefined();
    });
  });
});
