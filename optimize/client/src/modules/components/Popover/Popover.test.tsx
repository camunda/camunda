/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {mount, shallow} from 'enzyme';
import {act} from 'react';

import Popover from './Popover';

it('should do not display child content initially', () => {
  const node = shallow(<Popover trigger={<Popover.Button />}>Child content</Popover>);

  expect(node).not.toIncludeText('Child content');
});

it('should automatically open the popover on mount with the autoOpen prop', () => {
  const node = shallow(
    <Popover trigger={<Popover.Button />} autoOpen>
      Child content
    </Popover>
  );

  expect(node).toIncludeText('Child content');
});

it.each([
  {isTabTip: true, placement: 'bottom-end', height: '247px', scrollable: true},
  {isTabTip: false, placement: 'top-end', height: '425px', scrollable: false},
])('should use the available space for $placement near the bottom right', (scenario) => {
  const {isTabTip, placement, height, scrollable} = scenario;
  const container = document.createElement('div');
  const node = mount(
    <Popover autoOpen isTabTip={isTabTip} trigger={<Popover.Button>Open</Popover.Button>}>
      Content
    </Popover>,
    {attachTo: container}
  );
  const dialog = container.querySelector<HTMLElement>('.popoverContent')!;
  const button = container.querySelector('button')!;
  const width = jest.spyOn(document.body, 'clientWidth', 'get').mockReturnValue(1024);
  const previousHeight = window.innerHeight;
  try {
    window.innerHeight = 768;
    Object.defineProperties(dialog, {
      clientWidth: {value: 166},
      clientHeight: {value: 432},
    });
    Object.defineProperty(dialog.firstElementChild!, 'clientHeight', {value: 400});
    jest.spyOn(button, 'getBoundingClientRect').mockReturnValue({
      ...button.getBoundingClientRect(),
      left: 916,
      width: 86,
      top: 479,
      bottom: 511,
    });
    act(() => {
      window.dispatchEvent(new Event('resize'));
    });
    expect(
      container.querySelector('.Popover')!.classList.contains(`cds--popover--${placement}`)
    ).toBe(true);
    expect(dialog.style.height).toBe(height);
    expect(dialog.classList.contains('scrollable')).toBe(scrollable);
  } finally {
    width.mockRestore();
    window.innerHeight = previousHeight;
    node.unmount();
  }
});

it('should open/close popover based on listbox trigger', () => {
  const node = mount(
    <Popover trigger={<Popover.ListBox label="test">test</Popover.ListBox>}>Child content</Popover>
  );

  expect(node.find('.popoverContent').exists()).toBe(false);

  node.find('ListBox button').simulate('click');

  expect(node.find('.popoverContent').exists()).toBe(true);
});

it('should open/close popover based on button trigger', () => {
  const node = mount(
    <Popover trigger={<Popover.Button>test</Popover.Button>}>Child content</Popover>
  );

  expect(node.find('.popoverContent').exists()).toBe(false);

  node.find('ButtonTrigger button').simulate('click');

  expect(node.find('.popoverContent').exists()).toBe(true);
});
